package com.entropic.linux.runtime

import android.content.Context
import android.system.Os
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import com.entropic.linux.deploy.PermissionGateId
import com.entropic.linux.deploy.RootfsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class HealVerdictType {
    NOT_INSTALLED,
    FIXES_AVAILABLE,
    OPTIMAL_READY,
    ACTION_NEEDED
}

enum class HealActionId(
    val plainLabel: String,
    val affectedScopes: List<DiagScope>
) {
    CLEAR_TEMP_CACHE("Clear temporary download files to free space", listOf(DiagScope.HOST_HW)),
    LOCK_STANDARD_ENGINE("Switch to the compatible Standard Engine", listOf(DiagScope.UPROOT, DiagScope.PROOT)),
    ENABLE_SECCOMP_BYPASS("Turn on Android compatibility mode for Linux", listOf(DiagScope.PROOT)),
    REPAIR_SHARED_MEMORY("Fix Linux shared memory folder", listOf(DiagScope.PROOT)),
    REPAIR_BROKEN_PACKAGES("Repair incomplete Linux packages", listOf(DiagScope.ROOTFS_DE)),
    INSTALL_BROWSER_TERMINAL("Install browser terminal tool", listOf(DiagScope.ROOTFS_DE)),
    PULL_KGSL_DRIVER("Download Adreno hardware graphics pack", listOf(DiagScope.GPU, DiagScope.VAAPI_VIDEO)),
    PULL_PANVK_DRIVER("Download Mali hardware graphics pack", listOf(DiagScope.GPU)),
    ENABLE_VK_WSI_SAFE("Enable safe Vulkan screen presentation", listOf(DiagScope.GPU)),
    STEP_DOWN_UNSTABLE_GPU("Switch to the next verified graphics mode", listOf(DiagScope.GPU)),
    RESTORE_AUDIO_CONFIG("Restore Linux sound configuration", listOf(DiagScope.AUDIO)),
    SYNC_DNS_SERVERS("Refresh Linux internet DNS settings", listOf(DiagScope.NET_IPC)),
    OPTIMIZE_LOW_RAM_PROFILE("Tune desktop to 720p low-memory profile", listOf(DiagScope.HOST_HW, DiagScope.ROOTFS_DE)),
    OPTIMIZE_LIGHT_DESKTOP("Switch to lighter 720p desktop settings", listOf(DiagScope.HOST_HW, DiagScope.NET_IPC))
}

data class GuidedUserStep(
    val title: String,
    val detail: String,
    val permissionTarget: PermissionGateId? = null
)

data class ProposedSetup(
    val gpuPipe: GpuPipe,
    val rendererLabel: String,
    val engine: RuntimeEngine,
    val launchMode: LaunchMode,
    val deFlavor: DesktopFlavor,
    val displayWidth: Int,
    val displayHeight: Int,
    val displayDpi: Int,
    val vaapiEnabled: Boolean,
    val audioReady: Boolean,
    val summaryBullets: List<String>
) {
    val tierHeadline: String
        get() = when {
            launchMode == LaunchMode.HEADLESS_WEB -> "Hardware WebView Mode"
            gpuPipe == GpuPipe.TURNIP_ZINK -> "Top Tier — Turnip Vulkan + Zink"
            gpuPipe == GpuPipe.FREEDRENO -> "High Tier — Adreno Direct GL"
            gpuPipe == GpuPipe.PANVK_ZINK -> "Hardware Tier — Mali Vulkan Graphics"
            gpuPipe == GpuPipe.VENUS_ZINK -> "Hardware Tier — Universal Vulkan"
            gpuPipe == GpuPipe.VIRGL -> "Hardware Tier — Universal 3D"
            else -> "Stable 2D Mode (with Hardware Video)"
        }
}

data class HealAssessment(
    val verdict: HealVerdictType,
    val title: String,
    val message: String,
    val autoActions: List<HealActionId>,
    val guidedSteps: List<GuidedUserStep>,
    val proposedSetup: ProposedSetup?,
    val appliedSummary: List<String> = emptyList(),
    val snapshotBefore: String? = null
)

data class RecursiveHealOutcome(
    val finalDiag: DiagRunResult,
    val assessment: HealAssessment,
    val appliedSteps: List<String>,
    val cyclesRun: Int,
    val snapshotBefore: String?
)

class AutoHealEngine(
    private val context: Context,
    private val supervisor: ContainerSupervisor,
    private val prefs: PrefsStore,
    private val rootfsManager: RootfsManager,
    private val synthGenerator: SynthProcGenerator
) {
    private val diagRunner = SystemDiagnosticsRunner(context, supervisor, prefs)

    fun analyze(
        distro: DistroDefinition,
        diag: DiagRunResult,
        appliedSoFar: List<String> = emptyList(),
        snapshotBefore: String? = null
    ): HealAssessment {
        val caps = supervisor.hardwareProbe.probe()
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val fp = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
        val attempted = prefs.getAttemptedHealRules(distro.id, fp)

        val autoActions = linkedSetOf<HealActionId>()
        val guided = mutableListOf<GuidedUserStep>()

        fun propose(action: HealActionId) {
            if (action.name !in attempted) {
                autoActions += action
            }
        }

        if (diag.faults.any { it.code == FaultCode.LINUX_NOT_DEPLOYED }) {
            if (diag.faults.any { it.code == FaultCode.PERMISSIONS_MISSING }) {
                guided += GuidedUserStep(
                    "Finish Phone Setup first",
                    "Complete the remaining required items in the Setup tab before installing.",
                    PermissionGateId.ALL_FILES_STORAGE
                )
            }
            return HealAssessment(
                verdict = HealVerdictType.NOT_INSTALLED,
                title = "${distro.displayName} is not installed yet",
                message = "Install ${distro.displayName} from the Systems tab first, then run System Check to optimize graphics, sound, and speed.",
                autoActions = emptyList(),
                guidedSteps = guided,
                proposedSetup = null,
                appliedSummary = appliedSoFar,
                snapshotBefore = snapshotBefore
            )
        }

        for (fault in diag.faults) {
            when (fault.code) {
                FaultCode.HOST_UNSUPPORTED_ABI, FaultCode.HOST_API_TOO_OLD -> {
                    guided += GuidedUserStep(fault.plainTitle, fault.plainDetail)
                }
                FaultCode.HOST_16K_PAGES -> {
                    guided += GuidedUserStep(
                        "16 KB phone memory layout",
                        "If Linux closes right away, open Developer Options and enable 16 KB App Compatibility.",
                        PermissionGateId.PHANTOM_PROCESS_GUARD
                    )
                }
                FaultCode.HOST_LOW_STORAGE -> {
                    if (hasClearableCache()) propose(HealActionId.CLEAR_TEMP_CACHE)
                    else guided += GuidedUserStep(fault.plainTitle, "Free up at least 4.5 GB of storage on your phone.")
                }
                FaultCode.HOST_LOW_RAM_GUI -> {
                    if (cfg.launchMode == LaunchMode.DESKTOP) {
                        propose(HealActionId.OPTIMIZE_LOW_RAM_PROFILE)
                    }
                }
                FaultCode.PERMISSIONS_MISSING -> {
                    guided += GuidedUserStep(
                        "Required Android permission missing",
                        fault.plainDetail,
                        PermissionGateId.ALL_FILES_STORAGE
                    )
                }
                FaultCode.PROOT_MISSING -> {
                    guided += GuidedUserStep(fault.plainTitle, fault.plainDetail)
                }
                FaultCode.PROOT_SECCOMP_TRAP, FaultCode.PROOT_EXEC_FAIL -> {
                    if (!cfg.prootNoSeccomp) {
                        propose(HealActionId.ENABLE_SECCOMP_BYPASS)
                    } else {
                        guided += GuidedUserStep(fault.plainTitle, fault.plainDetail)
                    }
                }
                FaultCode.PROOT_SHM_UNWRITABLE -> {
                    propose(HealActionId.REPAIR_SHARED_MEMORY)
                }
                FaultCode.UPROOT_IS_GPUD, FaultCode.UPROOT_FAILED -> {
                    propose(HealActionId.LOCK_STANDARD_ENGINE)
                }
                FaultCode.LINUX_DPKG_BROKEN, FaultCode.LINUX_LDD_MISSING -> {
                    propose(HealActionId.REPAIR_BROKEN_PACKAGES)
                }
                FaultCode.LINUX_TTYD_MISSING -> {
                    if (cfg.launchMode == LaunchMode.HEADLESS_WEB) {
                        propose(HealActionId.INSTALL_BROWSER_TERMINAL)
                    }
                }
                FaultCode.GPU_KGSL_VAULT_MISSING -> {
                    propose(HealActionId.PULL_KGSL_DRIVER)
                }
                FaultCode.GPU_PANVK_VAULT_MISSING -> {
                    propose(HealActionId.PULL_PANVK_DRIVER)
                }
                FaultCode.GPU_TURNIP_FAILED -> {
                    if (!cfg.vkWsiSoftwarePresent && cfg.gpuPipe == GpuPipe.TURNIP_ZINK) {
                        propose(HealActionId.ENABLE_VK_WSI_SAFE)
                    }
                }
                FaultCode.GPU_FREEDRENO_FAILED, FaultCode.GPU_R3_FAILED -> {
                    if (diag.bestVerifiedPipe != null && diag.bestVerifiedPipe != cfg.latchedPipe) {
                        propose(HealActionId.STEP_DOWN_UNSTABLE_GPU)
                    }
                }
                FaultCode.AUDIO_ASOUND_MISSING -> {
                    propose(HealActionId.RESTORE_AUDIO_CONFIG)
                }
                FaultCode.AUDIO_MKFIFO_UNAVAILABLE -> {
                    guided += GuidedUserStep(fault.plainTitle, fault.plainDetail)
                }
                FaultCode.NET_DNS_FAILED -> {
                    propose(HealActionId.SYNC_DNS_SERVERS)
                }
                FaultCode.NET_OFFLINE -> {
                    guided += GuidedUserStep(fault.plainTitle, fault.plainDetail)
                }
                FaultCode.OS_PHANTOM_KILL_REPEAT -> {
                    if (cfg.displayWidth > 1280 || cfg.deFlavor != DesktopFlavor.LXQT) {
                        propose(HealActionId.OPTIMIZE_LIGHT_DESKTOP)
                    }
                    if (!PhantomProcessGate.isUnlocked(context, prefs)) {
                        guided += GuidedUserStep(
                            "Android background limit active",
                            "Open Developer Options and turn on 'Disable child process restrictions'.",
                            PermissionGateId.PHANTOM_PROCESS_GUARD
                        )
                    }
                }
                // Info / non-blocking notices
                FaultCode.GPU_R2_ZINK_HIJACKED,
                FaultCode.GPU_VIRGL_NOT_BUNDLED,
                FaultCode.GPU_SOFTWARE_ONLY,
                FaultCode.VAAPI_DRIVER_MISSING,
                FaultCode.VAAPI_NO_HW_CODECS,
                FaultCode.LINUX_NOT_DEPLOYED -> Unit
            }
        }

        val proposed = buildBestWorkingSetup(distro, diag, caps)

        if (autoActions.isNotEmpty()) {
            val count = autoActions.size
            val msg = buildString {
                appendLine("Found $count item(s) that can be fixed automatically:")
                appendLine()
                autoActions.forEach { a -> appendLine("• ${a.plainLabel}") }
                appendLine()
                append("Tap Fix Automatically and Entropic Linux will repair and re-test until the best setup is ready.")
            }
            return HealAssessment(
                verdict = HealVerdictType.FIXES_AVAILABLE,
                title = if (count == 1) "1 Issue Can Be Fixed Automatically" else "$count Issues Can Be Fixed Automatically",
                message = msg,
                autoActions = autoActions.toList(),
                guidedSteps = guided,
                proposedSetup = proposed,
                appliedSummary = appliedSoFar,
                snapshotBefore = snapshotBefore
            )
        }

        val blockingGuided = guided.filter { step ->
            diag.faults.any { it.severity == FaultSeverity.BLOCKER && it.plainTitle == step.title }
        }
        if (blockingGuided.isNotEmpty() || (guided.isNotEmpty() && proposed == null)) {
            val msg = buildString {
                if (appliedSoFar.isNotEmpty()) {
                    appendLine("Automatic fixes completed:")
                    appliedSoFar.forEach { appendLine("✓ $it") }
                    appendLine()
                }
                appendLine("Still needs your attention:")
                guided.forEach { g ->
                    appendLine("• ${g.title}: ${g.detail}")
                }
            }
            return HealAssessment(
                verdict = HealVerdictType.ACTION_NEEDED,
                title = "One Quick Step Needed",
                message = msg.trim(),
                autoActions = emptyList(),
                guidedSteps = guided,
                proposedSetup = proposed,
                appliedSummary = appliedSoFar,
                snapshotBefore = snapshotBefore
            )
        }

        val setup = proposed ?: buildFallbackSetup(caps, cfg)
        val msg = buildString {
            if (appliedSoFar.isNotEmpty()) {
                appendLine("Repairs completed:")
                appliedSoFar.forEach { appendLine("✓ $it") }
                appendLine()
            }
            appendLine("Verified best setup for your phone:")
            setup.summaryBullets.forEach { appendLine("• $it") }
            if (guided.isNotEmpty()) {
                appendLine()
                appendLine("Note:")
                guided.forEach { appendLine("• ${it.title}: ${it.detail}") }
            }
        }
        return HealAssessment(
            verdict = HealVerdictType.OPTIMAL_READY,
            title = setup.tierHeadline,
            message = msg.trim(),
            autoActions = emptyList(),
            guidedSteps = guided,
            proposedSetup = setup,
            appliedSummary = appliedSoFar,
            snapshotBefore = snapshotBefore
        )
    }

    suspend fun runRecursiveAutoHeal(
        distro: DistroDefinition,
        initialDiag: DiagRunResult,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit
    ): RecursiveHealOutcome = withContext(Dispatchers.IO) {
        val snapshot = prefs.snapshotDistroConfig(distro.id)
        prefs.clearAttemptedHealRules(distro.id)

        var currentDiag = initialDiag
        val appliedSteps = mutableListOf<String>()
        var cycles = 0

        while (cycles < MAX_CYCLES) {
            val assessment = analyze(distro, currentDiag, appliedSteps, snapshot)
            if (assessment.autoActions.isEmpty()) break

            cycles++
            val fp = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
            val scopesToRecheck = linkedSetOf<DiagScope>()
            val attemptedThisCycle = mutableListOf<String>()

            onProgress("Auto-Fix pass $cycles of $MAX_CYCLES...")
            onLog("[AUTO-FIX] Starting pass $cycles (${assessment.autoActions.size} fix item(s))...")

            for (action in assessment.autoActions) {
                attemptedThisCycle += action.name
                onProgress("Applying: ${action.plainLabel}")
                val ok = executeAction(distro, action, onLog)
                if (ok) {
                    appliedSteps += action.plainLabel
                    scopesToRecheck += action.affectedScopes
                }
            }
            prefs.recordAttemptedHealRules(distro.id, fp, attemptedThisCycle)

            if (scopesToRecheck.isEmpty()) break

            onProgress("Re-testing repaired components...")
            currentDiag = diagRunner.runScopes(
                scopes = scopesToRecheck.toList(),
                labelScope = DiagScope.FULL_ALL,
                distro = distro,
                exportToDownloads = false,
                onLog = onLog
            )
        }

        // Run one clean full verification pass so the final popup reflects the entire system accurately
        onProgress("Running final verification...")
        val finalDiag = diagRunner.runScopes(
            scopes = SystemDiagnosticsRunner.ALL_SCOPES,
            labelScope = DiagScope.FULL_ALL,
            distro = distro,
            exportToDownloads = true,
            onLog = onLog
        )
        val finalAssessment = analyze(distro, finalDiag, appliedSteps, snapshot)
        RecursiveHealOutcome(finalDiag, finalAssessment, appliedSteps, cycles, snapshot)
    }

    fun applyProposedSetup(distro: DistroDefinition, setup: ProposedSetup) {
        // Heal flows are user-facing one-click actions: a loud runtime-file failure
        // (ENOSPC/EACCES) inside generateAll previously escaped to the UI process's
        // default handler and crashed it from a heal-popup button. Contain it here:
        // the prefs setup still applies, only the runtime-file regeneration is skipped,
        // and the failure is surfaced as the distro's lastError for the next popup.
        val caps = supervisor.hardwareProbe.probe()
        val fp = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
        val updated = prefs.updateDistroConfig(distro.id, distro.defaultDe) {
            it.copy(
                gpuPipe = setup.gpuPipe,
                gpuAutoSelect = true,
                latchedPipe = setup.gpuPipe,
                lastProbeRenderer = setup.rendererLabel,
                probeFingerprint = fp,
                runtimeEngine = setup.engine,
                uprootVerified = (setup.engine == RuntimeEngine.UPROOT),
                launchMode = setup.launchMode,
                deFlavor = setup.deFlavor,
                displayWidth = setup.displayWidth,
                displayHeight = setup.displayHeight,
                displayDpi = setup.displayDpi,
                vaapiEnabled = setup.vaapiEnabled,
                lastError = ""
            )
        }
        runCatching {
            synthGenerator.generateAll(
                config = updated,
                safeGraphicsOverride = (setup.gpuPipe == GpuPipe.SOFTWARE),
                activePipe = setup.gpuPipe,
                abiKey = distro.mesaAbiKey,
                caps = caps,
                ladderResolver = supervisor.ladderResolver,
                launchModeOverride = setup.launchMode,
                // R7-27: without distroId the generated proc set lands in the SHARED
                // runtime dir (the R6-17 caller family) and clobbers shared-dir state
                // concurrently consumed by OFFLINE flows (floor-init's display.env on a
                // mid-deploy distro). All LIVE sessions read node-isolated dirs, so this
                // is cross-flow, not cross-live-session — but write to the node dir anyway.
                distroId = distro.id
            )
        }.onFailure { err ->
            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(lastError = "Heal setup applied, but runtime file regeneration failed: ${err.message}")
            }
        }
    }

    private suspend fun executeAction(
        distro: DistroDefinition,
        action: HealActionId,
        onLog: (String) -> Unit
    ): Boolean {
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val rootfsDir = EntropicContracts.distroBaseDir(context, distro.id)

        // R14 (audit M-3/KR-6): a SIGSTOPed hydrant KEEPS its kernel flock()s (e.g.
        // /var/lib/dpkg/lock) while frozen, and isDistroLive() reports PAUSED nodes as
        // live — a heal's fresh proot then blocked on the frozen holder until the
        // 45-MINUTE command watchdog, with the UI showing "Applying…" the whole time.
        // Refuse package-mutating / headless-command heals on a paused hydrant and say
        // so; pure host-side actions (cache clear, settings writes) stay allowed.
        val headlessAction = action in setOf(
            HealActionId.REPAIR_BROKEN_PACKAGES,
            HealActionId.INSTALL_BROWSER_TERMINAL
        )
        if (headlessAction &&
            runCatching { File(context.filesDir, "nodes").isDirectory }.getOrDefault(false)
        ) {
            val paused = DistroStateHub.refreshNow(context).liveHydrants
                .any { it.distroId == distro.id && it.phase == EntropicSessionService.PHASE_PAUSED }
            if (paused) {
                onLog("[AUTO-FIX] '${distro.displayName}' is suspended — resume it first (a frozen guest holds its package locks; the heal would block for the 45-minute watchdog).")
                return false
            }
        }

        return when (action) {
            HealActionId.CLEAR_TEMP_CACHE -> {
                // R14 (audit M-4/KR-10): the heal used to delete only files directly
                // under cache/ plus THIS distro's staging dir, while the storage audit
                // that proposed the heal (StorageGate.measureReclaimableBytes) measures
                // the whole cache tree + every distro's .staging + all 8 package-cache
                // paths — the "Reclaim X GB" promise then delivered a fraction of X.
                // Delegate to the reclaimer that owns exactly the measured set.
                val freed = StorageGate.reclaimInternalCaches(context)
                onLog("[AUTO-FIX] Cleared ${freed / (1024 * 1024)} MB of temporary/cache files.")
                true
            }
            HealActionId.LOCK_STANDARD_ENGINE -> {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(runtimeEngine = RuntimeEngine.PROOT, uprootVerified = false, lastError = "")
                }
                onLog("[AUTO-FIX] Locked Standard Engine (PRoot).")
                true
            }
            HealActionId.ENABLE_SECCOMP_BYPASS -> {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(prootNoSeccomp = true, lastError = "")
                }
                onLog("[AUTO-FIX] Enabled Android seccomp compatibility mode.")
                true
            }
            HealActionId.REPAIR_SHARED_MEMORY -> {
                val nodeShm = EntropicContracts.nodeShmDir(context, distro.id).apply { mkdirs() }
                runCatching { Os.chmod(nodeShm.absolutePath, 0x3FF) }
                val legacyShm = File(context.filesDir, "runtime_shm").apply { mkdirs() }
                runCatching { Os.chmod(legacyShm.absolutePath, 0x3FF) }
                if (rootfsDir.isDirectory) File(rootfsDir, "dev/shm").mkdirs()
                onLog("[AUTO-FIX] Restored writable shared memory folders (hydrant + fallback).")
                true
            }
            HealActionId.REPAIR_BROKEN_PACKAGES -> {
                if (!rootfsDir.isDirectory) return false
                val synth = synthGenerator.generateAll(cfg, safeGraphicsOverride = true, distroId = distro.id, preserveLiveState = EntropicContracts.isDistroLive(context, distro.id))
                val repairCmd = when (distro.pkgManager.lowercase()) {
                    "apk" -> "apk fix"
                    "xbps" -> "xbps-reconfigure -fa"
                    "pacman" -> "rm -f /var/lib/pacman/db.lck && pacman -Sy --noconfirm"
                    "dnf" -> "rpm --rebuilddb && (dnf -y check || dnf -y distro-sync)"
                    "zypper" -> "rpm --rebuilddb && ZYPP_SINGLE_RPMTRANS=0 zypper --non-interactive verify"
                    "portage" -> "emerge --getbinpkgonly --noreplace @system || true"
                    "nix" -> "nix-store --verify --check-contents --repair || true"
                    else -> "dpkg --configure -a && apt-get -o Dpkg::Options::=--force-unsafe-io -f install -y"
                }
                val res = supervisor.runHeadlessCommand(
                    distroId = distro.id,
                    rootfsDir = rootfsDir,
                    engine = RuntimeEngine.PROOT,
                    synth = synth,
                    extraEnv = mapOf("DEBIAN_FRONTEND" to "noninteractive"),
                    command = listOf("/bin/sh", "-c", repairCmd),
                    workDir = "/root",
                    prootNoSeccomp = cfg.prootNoSeccomp,
                    onLine = onLog
                )
                res.exitCode == 0
            }
            HealActionId.INSTALL_BROWSER_TERMINAL -> {
                if (!rootfsDir.isDirectory) return false
                val synth = synthGenerator.generateAll(cfg, safeGraphicsOverride = true, distroId = distro.id, preserveLiveState = EntropicContracts.isDistroLive(context, distro.id))
                val installCmd = when (distro.pkgManager.lowercase()) {
                    "apk" -> "apk add --no-cache ttyd"
                    "xbps" -> "xbps-install -Sy ttyd"
                    "pacman" -> "rm -f /var/lib/pacman/db.lck && pacman -Sy --noconfirm --needed ttyd"
                    "dnf" -> "dnf -y install ttyd"
                    "zypper" -> "ZYPP_SINGLE_RPMTRANS=0 zypper --non-interactive install --no-recommends ttyd"
                    "portage" -> "emerge --getbinpkgonly --noreplace www-apps/ttyd"
                    "nix" -> "NIX_REMOTE=local nix-env -iA nixpkgs.ttyd"
                    else -> "apt-get update -y && apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends ttyd"
                }
                val res = supervisor.runHeadlessCommand(
                    distroId = distro.id,
                    rootfsDir = rootfsDir,
                    engine = RuntimeEngine.PROOT,
                    synth = synth,
                    extraEnv = mapOf("DEBIAN_FRONTEND" to "noninteractive"),
                    command = listOf("/bin/sh", "-c", installCmd),
                    workDir = "/root",
                    prootNoSeccomp = cfg.prootNoSeccomp,
                    onLine = onLog
                )
                res.exitCode == 0
            }
            HealActionId.PULL_KGSL_DRIVER -> {
                rootfsManager.pullAndInstallVault(distro, "kgsl", onLog).success
            }
            HealActionId.PULL_PANVK_DRIVER -> {
                rootfsManager.pullAndInstallVault(distro, "panvk", onLog).success
            }
            HealActionId.ENABLE_VK_WSI_SAFE -> {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(vkWsiSoftwarePresent = true, dri3DisablePresentWaitFence = true)
                }
                onLog("[AUTO-FIX] Enabled safe Vulkan screen presentation.")
                true
            }
            HealActionId.STEP_DOWN_UNSTABLE_GPU -> {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(gpuAutoSelect = true, latchedPipe = null)
                }
                onLog("[AUTO-FIX] Cleared stalled graphics lock so the best verified mode takes over.")
                true
            }
            HealActionId.RESTORE_AUDIO_CONFIG -> {
                if (!rootfsDir.isDirectory) return false
                val asound = File(rootfsDir, "etc/asound.conf")
                asound.parentFile?.mkdirs()
                asound.writeText(EntropicContracts.CANONICAL_ASOUND_CONF)
                onLog("[AUTO-FIX] Restored /etc/asound.conf.")
                true
            }
            HealActionId.SYNC_DNS_SERVERS -> {
                val safeOverride = (cfg.gpuPipe == GpuPipe.SOFTWARE)
                // R6-17: only regenerate the distro-scoped synth. The previous second call
                // (generateAll without distroId) rewrote the SHARED runtime dir, clobbering
                // env/state of whichever distro is currently live mid-session.
                val targets = listOf(
                    synthGenerator.generateAll(cfg, safeGraphicsOverride = safeOverride, distroId = distro.id, preserveLiveState = EntropicContracts.isDistroLive(context, distro.id))
                )
                for (synth in targets) {
                    val text = runCatching { synth.resolvConf.readText() }.getOrDefault("")
                    if (!text.contains("1.1.1.1")) {
                        runCatching { synth.resolvConf.appendText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n") }
                    }
                }
                onLog("[AUTO-FIX] Refreshed Linux DNS servers for '${distro.id}' from Android network.")
                true
            }
            HealActionId.OPTIMIZE_LOW_RAM_PROFILE -> {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(
                        launchMode = LaunchMode.DESKTOP,
                        displayWidth = 1280,
                        displayHeight = 720,
                        displayDpi = 96
                    )
                }
                onLog("[AUTO-FIX] Tuned baremetal desktop to 720p low-memory profile.")
                true
            }
            HealActionId.OPTIMIZE_LIGHT_DESKTOP -> {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(
                        launchMode = LaunchMode.DESKTOP,
                        displayWidth = 1280,
                        displayHeight = 720,
                        displayDpi = 96
                    )
                }
                prefs.clearRecentSigkills(distro.id)
                onLog("[AUTO-FIX] Switched to lighter 720p desktop settings.")
                true
            }
        }
    }

    private fun buildBestWorkingSetup(
        distro: DistroDefinition,
        diag: DiagRunResult,
        caps: DeviceCaps
    ): ProposedSetup? {
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val bestPipe = diag.bestVerifiedPipe ?: return null
        val renderer = diag.verifiedPipes[bestPipe].orEmpty()
        val engine = if (supervisor.detectUprootRole() == UprootBinaryRole.CONTAINER_ENGINE && cfg.uprootVerified) {
            RuntimeEngine.UPROOT
        } else {
            RuntimeEngine.PROOT
        }
        val rootfsBase = EntropicContracts.distroBaseDir(context, distro.id)
        val effectiveDe = when {
            cfg.deFlavor == DesktopFlavor.LXQT && !File(rootfsBase, "usr/bin/startlxqt").exists() && File(rootfsBase, "usr/bin/startxfce4").exists() -> DesktopFlavor.XFCE
            cfg.deFlavor == DesktopFlavor.MATE && !File(rootfsBase, "usr/bin/mate-session").exists() && File(rootfsBase, "usr/bin/startxfce4").exists() -> DesktopFlavor.XFCE
            else -> cfg.deFlavor
        }
        val mode = if (caps.canRunGui) LaunchMode.DESKTOP else LaunchMode.HEADLESS_WEB
        val isSw2D = (bestPipe == GpuPipe.SOFTWARE && !cfg.forceNativeResOnSoftware && mode == LaunchMode.DESKTOP)
        val (w, h, dpi) = if (isSw2D) Triple(1280, 720, 96) else Triple(cfg.displayWidth, cfg.displayHeight, cfg.displayDpi)
        val audioOk = diag.faults.none { it.code == FaultCode.AUDIO_MKFIFO_UNAVAILABLE || it.code == FaultCode.AUDIO_ASOUND_MISSING }
        val vaOk = cfg.vaapiEnabled && diag.faults.none { it.code == FaultCode.VAAPI_NO_HW_CODECS }

        val bullets = buildList {
            val gpuLine = if (renderer.isNotBlank()) "${bestPipe.displayLabel} ($renderer)" else bestPipe.displayLabel
            add("Graphics: $gpuLine")
            if (GpuPipe.TURNIP_ZINK in diag.verifiedPipes && bestPipe != GpuPipe.TURNIP_ZINK) {
                add("Vulkan Graphics: Also verified & ready in Settings")
            }
            add("Video Acceleration: ${if (vaOk) "Hardware enabled" else "Software fallback"}")
            add("Sound: ${if (audioOk) "Ready" else "Muted (pipe unavailable)"}")
            add("Display: ${mode.displayLabel} (${w}x${h})")
            add("Engine: ${engine.displayLabel}")
        }

        return ProposedSetup(
            gpuPipe = bestPipe,
            rendererLabel = renderer.ifBlank { bestPipe.displayLabel },
            engine = engine,
            launchMode = mode,
            deFlavor = effectiveDe,
            displayWidth = w,
            displayHeight = h,
            displayDpi = dpi,
            vaapiEnabled = vaOk,
            audioReady = audioOk,
            summaryBullets = bullets
        )
    }

    private fun buildFallbackSetup(caps: DeviceCaps, cfg: com.entropic.linux.data.DistroRuntimeConfig): ProposedSetup {
        val mode = if (caps.canRunGui) LaunchMode.DESKTOP else LaunchMode.HEADLESS_WEB
        return ProposedSetup(
            gpuPipe = GpuPipe.SOFTWARE,
            rendererLabel = "Compatibility 2D Mode",
            engine = RuntimeEngine.PROOT,
            launchMode = mode,
            deFlavor = cfg.deFlavor,
            displayWidth = 1280,
            displayHeight = 720,
            displayDpi = 96,
            vaapiEnabled = cfg.vaapiEnabled,
            audioReady = true,
            summaryBullets = listOf(
                "Graphics: Compatibility 2D Mode",
                "Display: ${mode.displayLabel} (1280x720)",
                "Engine: Standard Engine (PRoot)"
            )
        )
    }

    private fun hasClearableCache(): Boolean {
        // R14 (audit M-4/KR-10): the proposal gate only counted >1MB files DIRECTLY
        // under cache/, so a full package-cache/staging reclaim could be available
        // while HOST_LOW_STORAGE skipped proposing the auto-fix. Gate on the same
        // measured set the action will actually reclaim.
        return StorageGate.measureReclaimableBytes(context) > 1024L * 1024L
    }

    companion object {
        private const val MAX_CYCLES = 4
    }
}
