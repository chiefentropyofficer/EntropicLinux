package com.entropic.linux.deploy

import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RegistryResolver
import com.entropic.linux.data.RuntimeEngine
import com.entropic.linux.runtime.ContainerSupervisor
import com.entropic.linux.runtime.RamTier
import com.entropic.linux.runtime.SynthProcGenerator
import com.entropic.linux.runtime.VaultInstallResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class DeployOutcome(
    val success: Boolean,
    val distroId: String,
    val summary: String,
    val uprootPromoted: Boolean = false
)

class RootfsManager(
    private val context: Context,
    private val catalog: DistroCatalog,
    private val prefs: PrefsStore,
    private val resolver: RegistryResolver,
    private val supervisor: ContainerSupervisor,
    private val synthGenerator: SynthProcGenerator,
    private val aliasManager: AliasManager
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Distro ids with a deployDistro()/importDistroSnapshot() currently in flight. Guards
    // reclaimOrphanStagingDirs() so an automatic staging sweep can never delete a live
    // deployment's tree, even if the ConsoleActivity that started it was recreated (its local
    // deployInProgress flag resets) while the deployment coroutine kept running.
    private val activeDeployDistroIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    suspend fun deployDistro(
        distro: DistroDefinition,
        onLog: (String) -> Unit,
        onStageProgress: (stage: Int, total: Int, label: String) -> Unit
    ): DeployOutcome = withContext(Dispatchers.IO) {
        val caps = supervisor.hardwareProbe.probe()
        if (!caps.canDeploy) {
            val msg = caps.hardBlockReason ?: "Device failed hardware floor check."
            onLog("[DEPLOY:ERR] $msg")
            recordFailure(distro, msg)
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        if (!caps.hasProotStack) {
            val msg = "Missing libproot.so or libproot-loader.so in jniLibs/arm64-v8a."
            onLog("[DEPLOY:ERR] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        if (!caps.hasBsdtar) {
            val msg = "Missing libbsdtar.so in jniLibs/arm64-v8a. Required for symlink-safe extraction."
            onLog("[DEPLOY:ERR] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        // R6-22: every other destructive op refuses while the hydrant is live — the
        // promotion below renames base/ aside and deletes it under a running PRoot
        // (per-syscall path resolution), ENOENTing the live session mid-run.
        if (EntropicContracts.isDistroLive(context, distro.id)) {
            val msg = "${distro.displayName} is currently running — stop it before deploying over it."
            onLog("[DEPLOY:ERR] $msg")
            recordFailure(distro, msg)
            return@withContext DeployOutcome(false, distro.id, msg)
        }

        val config = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val effectiveDe = if (caps.ramTier == RamTier.CONSTRAINED_LXQT || caps.ramTier == RamTier.HARD_BLOCK_LOW) {
            onLog("[PROBE] RAM tier '${caps.ramTier.label}' — locking default floor DE to LXQt + Openbox.")
            DesktopFlavor.LXQT
        } else {
            config.deFlavor
        }

        val cacheDir = EntropicContracts.cacheDirRoot(context)
        val stagingDir = EntropicContracts.distroStagingDir(context, distro.id)

        activeDeployDistroIds += distro.id
        try {
            onStageProgress(1, 7, "Resolving rootfs & isolated GPU vaults")
            val artifacts = resolver.resolveArtifacts(distro, config, onLog).getOrElse { err ->
                val msg = "Artifact resolution failed: ${err.message}"
                onLog("[DEPLOY:ERR] $msg")
                recordFailure(distro, msg)
                return@withContext DeployOutcome(false, distro.id, msg)
            }

            onStageProgress(2, 7, "Acquiring rootfs (${artifacts.rootfsSourceLabel})")
            if (!artifacts.rootfsIsLocalFile && !isValidSha256(artifacts.rootfsSha256)) {
                val msg = "Refusing unverified remote rootfs (${artifacts.rootfsSourceLabel}): no published SHA-256 digest available."
                onLog("[VERIFY:ERR] $msg")
                recordFailure(distro, msg)
                return@withContext DeployOutcome(false, distro.id, msg)
            }
            val rootfsArchive = if (artifacts.rootfsIsLocalFile) {
                File(artifacts.rootfsUrl)
            } else {
                val ext = if (artifacts.rootfsUrl.endsWith(".tar.gz", true)) "tar.gz" else "tar.xz"
                val dest = File(cacheDir, "${distro.id}-rootfs.$ext")
                val cacheValid = dest.isFile && dest.length() > 0L &&
                    isValidSha256(artifacts.rootfsSha256) &&
                    sha256Hex(dest).equals(artifacts.rootfsSha256, ignoreCase = true)
                if (cacheValid) {
                    onLog("[CACHE] Reusing verified ${dest.name} (${dest.length() / (1024 * 1024)} MB)")
                } else {
                    downloadResumable(artifacts.rootfsUrl, dest, "rootfs", artifacts.rootfsSha256, onLog)
                }
                dest
            }

            if (!verifyArchiveDigest(
                    archive = rootfsArchive,
                    expectedSha256 = artifacts.rootfsSha256,
                    label = "rootfs",
                    isLocalFile = artifacts.rootfsIsLocalFile,
                    onLog = onLog
                )
            ) {
                val msg = "Rootfs SHA-256 verification failed for ${rootfsArchive.name}."
                recordFailure(distro, msg)
                return@withContext DeployOutcome(false, distro.id, msg)
            }

            onStageProgress(3, 7, "Installing isolated GPU driver vaults (never mutating /usr/lib)")
            var installedKgslTag = config.installedMesaTag
            var installedPanvkTag = config.installedPanvkTag

            val isMuslDistro = distro.libc.equals("musl", ignoreCase = true) || distro.mesaAbiKey == "musl_native"
            if (!distro.gpuVaultSupported) {
                // A6: honor the registry's capability gate — never stage (or prompt to download)
                // a glibc driver vault for a distro whose tier cannot install it.
                val why = distro.gpuVaultNote.ifBlank {
                    if (isMuslDistro) "musl libc cannot load glibc vaults" else "vault ABI unsupported on this base"
                }
                onLog("[VAULT:skip] ${distro.displayName} runs without glibc GPU vaults — $why.")
            } else {
                val kgslAlreadyReady = config.localMesaPath.isBlank() &&
                    !artifacts.mesaTag.isNullOrBlank() &&
                    supervisor.vaultManager.isVaultReady(distro.mesaAbiKey, "kgsl") &&
                    supervisor.vaultManager.getVaultTag(distro.mesaAbiKey, "kgsl") == artifacts.mesaTag
                if (kgslAlreadyReady) {
                    installedKgslTag = artifacts.mesaTag.ifBlank { installedKgslTag }
                    onLog("[VAULT:kgsl] Already installed (${artifacts.mesaTag}); skipping re-download.")
                } else if (!artifacts.mesaUrl.isNullOrBlank() && (caps.kgslExists || config.localMesaPath.isNotBlank())) {
                    val kgslArchive = acquireVerifiedDriverArchive(
                        urlOrPath = artifacts.mesaUrl,
                        isLocalFile = artifacts.mesaIsLocalFile,
                        expectedSha256 = artifacts.mesaSha256,
                        cacheFile = File(cacheDir, artifacts.mesaAssetName ?: "${distro.mesaAbiKey}-kgsl.tar.gz"),
                        label = "kgsl",
                        onLog = onLog
                    )
                    val turnipArchive = if (!artifacts.turnipUrl.isNullOrBlank() && !artifacts.mesaIsLocalFile) {
                        acquireVerifiedDriverArchive(
                            urlOrPath = artifacts.turnipUrl,
                            isLocalFile = false,
                            expectedSha256 = artifacts.turnipSha256,
                            cacheFile = File(cacheDir, artifacts.turnipAssetName ?: "${distro.mesaAbiKey}-turnip.tar.gz"),
                            label = "turnip",
                            onLog = onLog
                        )
                    } else null

                    if (kgslArchive != null && kgslArchive.isFile) {
                        val res = supervisor.vaultManager.installVaultFromArchive(
                            abiKey = distro.mesaAbiKey,
                            vaultId = "kgsl",
                            tag = artifacts.mesaTag ?: "unknown",
                            baseArchive = kgslArchive,
                            overlayArchive = turnipArchive,
                            onLog = onLog
                        )
                        if (res.success) installedKgslTag = res.tag
                    }
                }

                if (!artifacts.panvkUrl.isNullOrBlank() && (caps.maliExists || config.localPanvkPath.isNotBlank())) {
                    val panvkArchive = acquireVerifiedDriverArchive(
                        urlOrPath = artifacts.panvkUrl,
                        isLocalFile = artifacts.panvkIsLocalFile,
                        expectedSha256 = artifacts.panvkSha256,
                        cacheFile = File(cacheDir, artifacts.panvkAssetName ?: "${distro.mesaAbiKey}-panvk.tar.gz"),
                        label = "panvk",
                        onLog = onLog
                    )
                    if (panvkArchive != null && panvkArchive.isFile) {
                        val res = supervisor.vaultManager.installVaultFromArchive(
                            abiKey = distro.mesaAbiKey,
                            vaultId = "panvk",
                            tag = artifacts.panvkTag ?: "unknown",
                            baseArchive = panvkArchive,
                            overlayArchive = null,
                            onLog = onLog
                        )
                        if (res.success) installedPanvkTag = res.tag
                    }
                }
            }

            onStageProgress(4, 7, "Extracting rootfs into .staging")
            if (stagingDir.exists()) {
                onLog("[DEPLOY] Clearing previous staging directory...")
                EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
            }
            stagingDir.mkdirs()

            // Remote archives are SHA-256-gated (content is ours), so the traversal listing pass
            // is only spent on local user-imported files where the exposure actually exists.
            val extractCode = extractWithBsdtar(
                rootfsArchive,
                stagingDir,
                onLog,
                guardTraversal = artifacts.rootfsIsLocalFile
            )
            if (extractCode != 0) {
                val msg = "libbsdtar.so extraction failed with exit code $extractCode"
                onLog("[DEPLOY:ERR] $msg")
                recordFailure(distro, msg)
                return@withContext DeployOutcome(false, distro.id, msg)
            }
            onLog("[DEPLOY] Rootfs extracted cleanly into ${stagingDir.name}.")

            onStageProgress(5, 7, "Running entropic-floor-init.sh (${distro.initSystem} shadow, ${config.guiTier.wireValue.uppercase()} GUI)")
            val runtimeDir = EntropicContracts.entropicRuntimeDir(context)
            val shadowScript = File(runtimeDir, "entropic-systemd-shadow.sh")
            runCatching {
                context.assets.open("scripts/entropic-systemd-shadow.sh").use { input ->
                    shadowScript.outputStream().use { output -> input.copyTo(output) }
                }
                Os.chmod(shadowScript.absolutePath, 0x1ED)
            }
            val initAdaptersDir = File(runtimeDir, "init-adapters").apply { mkdirs() }
            listOf(
                "init-adapter-common.sh",
                "init-adapter-systemd.sh",
                "init-adapter-openrc.sh",
                "init-adapter-runit.sh",
                "init-adapter-sysv.sh",
                "init-adapter-dinit.sh",
                "init-adapter-s6.sh"
            ).forEach { name ->
                runCatching {
                    val out = File(initAdaptersDir, name)
                    context.assets.open("scripts/init-adapters/$name").use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                    Os.chmod(out.absolutePath, 0x1ED)
                }
            }
            // R7-34: stage per-distro (distro-hook-<id>.sh), mirroring the session-side
            // per-distro staging — the old shared plain name let distro Y's deploy clobber
            // the hook while distro X's deploy/fatgui was still sourcing it, installing
            // wrong-distro packages into X's rootfs.
            val hookOut = File(runtimeDir, "distro-hook-${distro.id}.sh")
            runCatching { hookOut.delete() }
            runCatching {
                context.assets.open("scripts/distro-hooks/${distro.id}.sh").use { input ->
                    hookOut.outputStream().use { output -> input.copyTo(output) }
                }
                Os.chmod(hookOut.absolutePath, 0x1ED)
            }
            val floorScript = File(runtimeDir, "entropic-floor-init.sh")
            context.assets.open("scripts/entropic-floor-init.sh").use { input ->
                floorScript.outputStream().use { output -> input.copyTo(output) }
            }
            runCatching { Os.chmod(floorScript.absolutePath, 0x1ED) }
            val fatGuiScript = File(runtimeDir, "entropic-fatgui-apply.sh")
            runCatching {
                context.assets.open("scripts/entropic-fatgui-apply.sh").use { input ->
                    fatGuiScript.outputStream().use { output -> input.copyTo(output) }
                }
                Os.chmod(fatGuiScript.absolutePath, 0x1ED)
            }
            DatumOverlayManager.stageThemeSyncScript(context, runtimeDir)
            val overlayResult = supervisor.datumOverlayManager.ensureInstalled(stagingDir, onLog)
            if (!overlayResult.ok) {
                onLog("[DATUM:WARN] ${overlayResult.detail}")
            }

            val guiEligibility = com.entropic.linux.runtime.GuiTierSelector.evaluate(caps, distro)
            val effectiveFatClass = if (config.guiTier == com.entropic.linux.data.GuiTier.FAT) {
                if (config.guiWmSafe) "A" else guiEligibility.effectiveFatClass.ifBlank { "A" }
            } else {
                "none"
            }

            val synth = synthGenerator.generateAll(
                config = config.copy(deFlavor = effectiveDe),
                safeGraphicsOverride = true,
                abiKey = distro.mesaAbiKey,
                caps = caps,
                ladderResolver = supervisor.ladderResolver
            )
            val initEnv = mapOf(
                "ENTROPIC_DISTRO_ID" to distro.id,
                "ENTROPIC_DE" to effectiveDe.wireValue,
                "ENTROPIC_USER" to "entropic",
                "ENTROPIC_INIT_SYSTEM" to distro.initSystem,
                "ENTROPIC_GUI_TIER" to config.guiTier.wireValue,
                "ENTROPIC_FAT_CLASS" to effectiveFatClass,
                "ENTROPIC_GUI_WM_SAFE" to if (config.guiTier != com.entropic.linux.data.GuiTier.FAT || config.guiWmSafe || effectiveFatClass != "B") "1" else "0"
            )

            val initResult = supervisor.runHeadlessCommand(
                distroId = distro.id,
                rootfsDir = stagingDir,
                engine = RuntimeEngine.PROOT,
                synth = synth,
                extraEnv = initEnv,
                command = listOf("/bin/sh", "/tmp/entropic/entropic-floor-init.sh"),
                workDir = "/root",
                includeUserMounts = false
            ) { line ->
                onLog(line)
                parseStageMarker(line)?.let { (st, tot, label) ->
                    onStageProgress(5, 7, "Floor init [$st/$tot]: $label")
                }
            }

            if (initResult.exitCode != 0) {
                val msg = "entropic-floor-init.sh exited with code ${initResult.exitCode}. Staging preserved for recovery."
                onLog("[DEPLOY:ERR] $msg")
                recordFailure(distro, msg)
                return@withContext DeployOutcome(false, distro.id, msg)
            }

            onStageProgress(6, 7, "Promoting staging rootfs atomically")
            val distroRoot = EntropicContracts.distroRootDir(context, distro.id).apply { mkdirs() }
            val baseDir = EntropicContracts.distroBaseDir(context, distro.id)
            val upperDir = EntropicContracts.distroUpperDir(context, distro.id)
            val oldBackup = File(distroRoot, "base.old")

            EntropicContracts.deleteTreeSafely(oldBackup, context.filesDir)
            if (baseDir.exists()) {
                check(baseDir.renameTo(oldBackup)) { "Failed to move existing base/ aside before promotion" }
            }
            if (!stagingDir.renameTo(baseDir)) {
                if (oldBackup.exists()) oldBackup.renameTo(baseDir)
                error("Atomic rename of .staging -> base/ failed")
            }
            EntropicContracts.deleteTreeSafely(oldBackup, context.filesDir)
            // R6-6: same stale-shadowing rule on redeploy — a pre-existing upper/ from the
            // previous install would shadow the freshly promoted base.
            if (upperDir.exists()) {
                EntropicContracts.deleteTreeSafely(upperDir, context.filesDir)
            }
            upperDir.mkdirs()
            EntropicContracts.scratchDir(context, distro.id).mkdirs()

            onStageProgress(7, 7, "Running algorithmic display driver & uProot staging probe")
            val uprootOk = supervisor.probeUprootCompatibility(distro.id, config, synth, onLog)
            val chosenEngine = if (uprootOk) RuntimeEngine.UPROOT else RuntimeEngine.PROOT
            val fingerprint = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
            val driverScorecard = com.entropic.linux.runtime.DisplayDriverSelector.probeAndSelect(
                context = context,
                distro = distro,
                cfg = config.copy(deFlavor = effectiveDe),
                caps = caps,
                effectivePipe = if (distro.libc.equals("musl", ignoreCase = true)) GpuPipe.SOFTWARE else config.gpuPipe,
                onLog = onLog
            )

            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(
                    isDeployed = true,
                    // R15 (audit F-17): a re-deploy (in-place upgrade path) silently
                    // unpinned a drawer alias the user had deliberately pinned — preserve
                    // the pin when this distro was already deployed; fresh deploys still
                    // start unpinned (deployed-in-app-first, pin on request).
                    aliasEnabled = if (it.isDeployed) it.aliasEnabled else false,
                    deFlavor = effectiveDe,
                    runtimeEngine = chosenEngine,
                    uprootVerified = uprootOk,
                    gpuAutoSelect = true,
                    latchedPipe = null,
                    demotedPipes = emptySet(),
                    probeFingerprint = fingerprint,
                    launchMode = caps.recommendedLaunchMode,
                    latchedDisplayDriver = driverScorecard.selected,
                    displayDriverSummary = driverScorecard.summary,
                    installedMesaTag = installedKgslTag,
                    installedPanvkTag = installedPanvkTag,
                    lastError = ""
                )
            }

            aliasManager.syncAllAliases()
            onLog("[ALIAS] Deployed in-app first. Tap 'Pin to Drawer' on the distro card to add an OS launcher icon.")

            // Clone device Master Silicon Blueprint automatically onto newly deployed distro (zero re-probing)
            val hwSig = com.entropic.linux.conduit.ConduitAdapterStore.computeHardwareSignature(caps)
            val masterBlueprint = com.entropic.linux.conduit.ConduitAdapterStore.loadBlueprint(context, hwSig)
            if (masterBlueprint != null) {
                val deployedCfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
                val compiler = com.entropic.linux.conduit.ConduitCubeCompiler(
                    context,
                    supervisor,
                    com.entropic.linux.runtime.SynthProcGenerator(context)
                )
                val cloned = compiler.cloneFromBlueprint(
                    blueprint = masterBlueprint,
                    targetDistro = distro,
                    targetCfg = deployedCfg,
                    caps = caps,
                    prefs = prefs,
                    overwriteAdvanced = false
                )
                if (cloned != null) {
                    onLog("[BLUEPRINT] Cloned Master Hardware Adapter (${cloned.scorecard.percentage}% • ${cloned.verifiedRenderer}) -> ${distro.displayName}")
                }
            }

            val summary = "${distro.displayName} deployed (${chosenEngine.wireValue.uppercase()}, DE=${effectiveDe.wireValue}, kgsl=${installedKgslTag.ifBlank { "none" }})."
            onLog("[DEPLOY:OK] $summary")
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            DeployOutcome(success = true, distroId = distro.id, summary = summary, uprootPromoted = uprootOk)
        } catch (err: Throwable) {
            // R14 (audit M-37/KD-4): leaving the Console mid-deploy cancels the calling
            // scope — that is navigation, not an install failure, and must not be
            // persisted into last_error as "…StandaloneCoroutine was cancelled".
            if (err is kotlinx.coroutines.CancellationException) throw err
            val msg = "Deployment exception: ${err.message}"
            onLog("[DEPLOY:ERR] $msg")
            recordFailure(distro, msg)
            DeployOutcome(false, distro.id, msg)
        } finally {
            activeDeployDistroIds -= distro.id
        }
    }

    /**
     * Reclaims multi-GB .staging trees left behind by failed deploys. Staging is deliberately
     * preserved "for recovery" after a failure, but if the user never retries, nothing else
     * freed it — one failed 3-5 GB deploy would permanently occupy the space the next attempt
     * needs. Safe by construction: distros with a deploy currently in flight are skipped.
     * Called automatically from ConsoleActivity.onResume (no deploy in progress).
     */
    suspend fun reclaimOrphanStagingDirs(onLog: (String) -> Unit = {}): Unit =
        withContext(Dispatchers.IO) {
            // R6-14: sweep the FILESYSTEM, not the catalog — staging trees belonging to ids
            // that a registry migration later pruned (the documented schema-3→4 retire
            // class) were unreachable by the catalog-driven sweep and lingered as invisible
            // multi-GB orphans no uninstall path could touch.
            val stagingRoot = EntropicContracts.distrosDir(context)
            val names = runCatching { stagingRoot.list() }.getOrNull() ?: return@withContext
            for (name in names) {
                if (!name.endsWith(".staging")) continue
                val distroId = name.removeSuffix(".staging")
                if (distroId in activeDeployDistroIds) continue
                val stagingDir = File(stagingRoot, name)
                if (!stagingDir.isDirectory) continue
                val ok = runCatching {
                    EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
                }.getOrDefault(false)
                onLog(
                    if (ok) "[RECLAIM] Cleared orphaned staging for $distroId."
                    else "[RECLAIM:WARN] Could not fully clear staging for $distroId."
                )
            }
        }

    suspend fun pullAndInstallVault(
        distro: DistroDefinition,
        vaultId: String,
        onLog: (String) -> Unit
    ): VaultInstallResult = withContext(Dispatchers.IO) {
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val cacheDir = EntropicContracts.cacheDirRoot(context)

        val localPath = if (vaultId == "panvk") cfg.localPanvkPath else cfg.localMesaPath
        if (localPath.isNotBlank() && File(localPath).isFile) {
            val res = supervisor.vaultManager.installVaultFromArchive(
                abiKey = distro.mesaAbiKey,
                vaultId = vaultId,
                tag = "local",
                baseArchive = File(localPath),
                overlayArchive = null,
                onLog = onLog
            )
            if (res.success) {
                recordVaultUpdate(distro, vaultId, res.tag)
            }
            return@withContext res
        }

        val channel = if (vaultId == "panvk") RegistryResolver.CHANNEL_PANVK else RegistryResolver.CHANNEL_KGSL
        val hit = resolver.resolveDriverVaultOnly(distro, cfg, channel, onLog).getOrElse { err ->
            val msg = "GitHub release query failed for $vaultId: ${err.message}"
            onLog("[VAULT:ERR] $msg")
            return@withContext VaultInstallResult(false, vaultId, distro.mesaAbiKey, "", 0, msg)
        } ?: return@withContext VaultInstallResult(
            false, vaultId, distro.mesaAbiKey, "", 0,
            "No matching arm64 $vaultId release found for ABI '${distro.mesaAbiKey}'."
        )

        val archive = acquireVerifiedDriverArchive(
            urlOrPath = hit.downloadUrl,
            isLocalFile = false,
            expectedSha256 = hit.sha256,
            cacheFile = File(cacheDir, hit.assetName),
            label = vaultId,
            onLog = onLog
        ) ?: return@withContext VaultInstallResult(
            false,
            vaultId,
            distro.mesaAbiKey,
            hit.tag,
            0,
            "Refused $vaultId archive (${hit.assetName}): download or SHA-256 verification failed."
        )

        val overlayFile = if (vaultId == "kgsl") {
            resolver.resolveDriverVaultOnly(distro, cfg, RegistryResolver.CHANNEL_TURNIP, onLog)
                .getOrNull()?.let { t ->
                    acquireVerifiedDriverArchive(
                        urlOrPath = t.downloadUrl,
                        isLocalFile = false,
                        expectedSha256 = t.sha256,
                        cacheFile = File(cacheDir, t.assetName),
                        label = "turnip",
                        onLog = onLog
                    )
                }
        } else null

        val res = supervisor.vaultManager.installVaultFromArchive(
            abiKey = distro.mesaAbiKey,
            vaultId = vaultId,
            tag = hit.tag,
            baseArchive = archive,
            overlayArchive = overlayFile,
            onLog = onLog
        )
        if (res.success) {
            recordVaultUpdate(distro, vaultId, res.tag)
        }
        res
    }

    private fun recordVaultUpdate(distro: DistroDefinition, vaultId: String, tag: String) {
        val fp = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
        prefs.updateDistroConfig(distro.id, distro.defaultDe) {
            it.copy(
                installedMesaTag = if (vaultId == "kgsl") tag else it.installedMesaTag,
                installedPanvkTag = if (vaultId == "panvk") tag else it.installedPanvkTag,
                demotedPipes = emptySet(),
                latchedPipe = null,
                probeFingerprint = fp
            )
        }
        // Re-project Master Silicon Blueprint immediately so newly pulled GPU vault paths take effect without rebuilding
        runCatching {
            val caps = supervisor.hardwareProbe.probe()
            val hwSig = com.entropic.linux.conduit.ConduitAdapterStore.computeHardwareSignature(caps)
            val bp = com.entropic.linux.conduit.ConduitAdapterStore.loadBlueprint(context, hwSig)
            if (bp != null && EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
                val updatedCfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
                val compiler = com.entropic.linux.conduit.ConduitCubeCompiler(
                    context,
                    supervisor,
                    com.entropic.linux.runtime.SynthProcGenerator(context)
                )
                compiler.cloneFromBlueprint(bp, distro, updatedCfg, caps, prefs, overwriteAdvanced = false)
            }
        }
        com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
    }

    suspend fun wipeDistro(distro: DistroDefinition, onLog: (String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            if (EntropicContracts.isDistroLive(context, distro.id)) {
                onLog("[WIPE:WARN] Stop ${distro.displayName}'s active/suspended session before wiping it.")
                return@withContext false
            }
            onLog("[WIPE] Removing rootfs, overlay, hydrant state, and scratch for ${distro.displayName} (symlink-safe; mounted Android folders untouched)...")
            val rootOk = EntropicContracts.deleteTreeSafely(EntropicContracts.distroRootDir(context, distro.id), context.filesDir)
            val stageOk = EntropicContracts.deleteTreeSafely(EntropicContracts.distroStagingDir(context, distro.id), context.filesDir)
            val scratchOk = EntropicContracts.deleteTreeSafely(EntropicContracts.scratchDir(context, distro.id), context.filesDir)
            val nodeOk = EntropicContracts.deleteTreeSafely(EntropicContracts.nodeBaseDir(context, distro.id), context.filesDir)
            if (!rootOk || !stageOk || !scratchOk || !nodeOk) {
                onLog("[WIPE:WARN] Some entries could not be deleted (root=$rootOk stage=$stageOk scratch=$scratchOk node=$nodeOk); external mounts were preserved untouched.")
            }

            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(
                    isDeployed = false,
                    aliasEnabled = false,
                    uprootVerified = false,
                    latchedPipe = null,
                    demotedPipes = emptySet(),
                    lastProbeRenderer = "",
                    lastError = ""
                )
            }
            aliasManager.syncAllAliases()
            onLog("[WIPE] Completed cleanly for ${distro.displayName} (shared GPU vaults and Android folders preserved).")
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            true
        }

    /**
     * Resets a deployed distro back to its fresh post-deploy ("not yet run") state.
     *
     * Keeps the deployed `base/` rootfs, shared GPU vaults, and mounted Android folders intact,
     * while clearing runtime overlay changes (`upper/`), conduit/adapter/chamber cache,
     * scratch/node runtime directories, ephemeral DATUM driver state, crash/heal counters,
     * and latched/demoted runtime config fields.
     */
    suspend fun resetDistroToDeployState(distro: DistroDefinition, onLog: (String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            if (EntropicContracts.isDistroLive(context, distro.id)) {
                onLog("[RESET:WARN] Stop ${distro.displayName}'s active/suspended session before resetting it.")
                return@withContext false
            }
            if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
                onLog("[RESET:ERR] ${distro.displayName} is not installed.")
                return@withContext false
            }
            onLog("[RESET] Resetting ${distro.displayName} to deploy state (preserving base rootfs, shared GPU vaults, and mounted Android folders)...")
            val upperDir = EntropicContracts.distroUpperDir(context, distro.id)
            val upperOk = EntropicContracts.deleteTreeSafely(upperDir, context.filesDir)
            upperDir.mkdirs()
            val conduitOk = EntropicContracts.deleteTreeSafely(EntropicContracts.distroConduitDir(context, distro.id), context.filesDir)
            val scratchOk = EntropicContracts.deleteTreeSafely(EntropicContracts.scratchDir(context, distro.id), context.filesDir)
            val nodeOk = EntropicContracts.deleteTreeSafely(EntropicContracts.nodeBaseDir(context, distro.id), context.filesDir)
            if (!upperOk || !conduitOk || !scratchOk || !nodeOk) {
                onLog("[RESET:WARN] Some runtime entries could not be deleted (upper=$upperOk conduit=$conduitOk scratch=$scratchOk node=$nodeOk); external mounts were preserved untouched.")
            }

            com.entropic.linux.runtime.EntropicSessionService.activeDatumDrivers.remove(distro.id)
            prefs.clearAttemptedHealRules(distro.id)
            prefs.clearRecentSigkills(distro.id)
            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(
                    isDeployed = true,
                    gpuAutoSelect = true,
                    latchedPipe = null,
                    demotedPipes = emptySet(),
                    probeFingerprint = "",
                    lastProbeRenderer = "",
                    displayDriver = com.entropic.linux.data.DisplayDriver.AUTO,
                    latchedDisplayDriver = null,
                    displayDriverSummary = "",
                    guiWmSafe = true,
                    vramBudgetMb = 0,
                    forceNativeResOnSoftware = false,
                    dri3DisablePresentWaitFence = false,
                    vkWsiSoftwarePresent = false,
                    prootNoSeccomp = false,
                    lastError = ""
                )
            }
            onLog("[RESET] ${distro.displayName} reset cleanly to fresh deploy state.")
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            true
        }

    fun snapshotFileFor(distroId: String): File {
        val publicDir = File(
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
            "EntropicLinux"
        )
        val targetDir = if (android.os.Environment.isExternalStorageManager()) {
            publicDir.apply { mkdirs() }
        } else {
            (context.getExternalFilesDir("backups") ?: File(context.filesDir, "backups")).apply { mkdirs() }
        }
        return File(targetDir, "${distroId}-snapshot.tar.gz")
    }

    suspend fun exportDistroSnapshot(distro: DistroDefinition, onLog: (String) -> Unit): File? =
        withContext(Dispatchers.IO) {
            if (EntropicContracts.isDistroLive(context, distro.id)) {
                onLog("[SNAPSHOT:WARN] Stop ${distro.displayName} before exporting a clean snapshot.")
                return@withContext null
            }
            val baseDir = EntropicContracts.distroBaseDir(context, distro.id)
            if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
                onLog("[SNAPSHOT:ERR] ${distro.displayName} is not installed.")
                return@withContext null
            }
            val outFile = snapshotFileFor(distro.id)
            val tmpFile = File(outFile.parentFile, "${outFile.name}.part")
            tmpFile.delete()
            onLog("[SNAPSHOT] Archiving ${distro.displayName} -> ${outFile.absolutePath} ...")
            val cmd = listOf(
                supervisor.bsdtarBin.absolutePath,
                "-czf", tmpFile.absolutePath,
                "--exclude=./var/cache/apt/archives/*",
                "--exclude=./tmp/*",
                "--exclude=./dev/*",
                "--exclude=./proc/*",
                "--exclude=./sys/*",
                "-C", baseDir.absolutePath,
                "."
            )
            val rc = runCatching {
                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) onLog("[SNAPSHOT] $line")
                }
                proc.waitFor()
            }.getOrDefault(-1)
            if (rc == 0 && tmpFile.isFile && tmpFile.length() > 1024L && tmpFile.renameTo(outFile)) {
                onLog("[SNAPSHOT] Backup saved (${outFile.length() / (1024L * 1024L)} MB): ${outFile.absolutePath}")
                outFile
            } else {
                tmpFile.delete()
                onLog("[SNAPSHOT:ERR] Backup failed (exit=$rc). Check storage permissions & free space.")
                null
            }
        }

    suspend fun importDistroSnapshot(distro: DistroDefinition, onLog: (String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            activeDeployDistroIds += distro.id
            try {
                if (EntropicContracts.isDistroLive(context, distro.id)) {
                    onLog("[SNAPSHOT:WARN] Stop ${distro.displayName} before restoring a snapshot.")
                    return@withContext false
                }
                val srcFile = snapshotFileFor(distro.id)
                if (!srcFile.isFile || srcFile.length() < 1024L) {
                    onLog("[SNAPSHOT:ERR] No backup found at ${srcFile.absolutePath}")
                    return@withContext false
                }
                val stagingDir = EntropicContracts.distroStagingDir(context, distro.id)
                val baseDir = EntropicContracts.distroBaseDir(context, distro.id)
                EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
                stagingDir.mkdirs()
                onLog("[SNAPSHOT] Restoring ${srcFile.name} (${srcFile.length() / (1024L * 1024L)} MB) into staging...")
                val rc = extractWithBsdtar(srcFile, stagingDir, onLog)
                if (rc != 0 || !File(stagingDir, "etc/entropic/profile.conf").isFile) {
                    EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
                    onLog("[SNAPSHOT:ERR] Restore failed or archive missing etc/entropic/profile.conf (exit=$rc).")
                    return@withContext false
                }
                val oldBackup = File(EntropicContracts.distroRootDir(context, distro.id), "base.old")
                EntropicContracts.deleteTreeSafely(oldBackup, context.filesDir)
                baseDir.parentFile?.mkdirs()
                if (baseDir.exists()) baseDir.renameTo(oldBackup)
                if (!stagingDir.renameTo(baseDir)) {
                    if (oldBackup.exists()) oldBackup.renameTo(baseDir)
                    onLog("[SNAPSHOT:ERR] Failed to promote restored rootfs atomically.")
                    return@withContext false
                }
                EntropicContracts.deleteTreeSafely(oldBackup, context.filesDir)
                EntropicContracts.deleteTreeSafely(EntropicContracts.nodeBaseDir(context, distro.id), context.filesDir)
                // R6-6: the PRoot overlay upper/ holds every guest write since the snapshot
                // was taken and would shadow the restored base — leaving it in place made the
                // restore a silent no-op (resetDistroToDeployState already clears it; import
                // was the only base-swap that didn't).
                EntropicContracts.deleteTreeSafely(EntropicContracts.distroUpperDir(context, distro.id), context.filesDir)
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    // Match the deploy flow's opt-in default: the snapshot archive is a plain
                    // rootfs tarball and carries no drawer-alias preference, so restoring one
                    // never re-enables an alias on its own — "Pin to Drawer" opts in again.
                    it.copy(isDeployed = true, aliasEnabled = false, lastError = "")
                }
                aliasManager.syncAllAliases()
                onLog("[SNAPSHOT] Restored ${distro.displayName} cleanly.")
                com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
                true
            } finally {
                activeDeployDistroIds -= distro.id
            }
        }

    suspend fun installWorkstationSuite(
        distro: DistroDefinition,
        onLog: (String) -> Unit,
        onStageProgress: (Int, Int, String) -> Unit
    ): DeployOutcome = withContext(Dispatchers.IO) {
        if (EntropicContracts.isDistroLive(context, distro.id)) {
            val msg = "Stop ${distro.displayName} before installing the Workstation Suite."
            onLog("[WORKSUITE:WARN] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        val baseDir = EntropicContracts.distroBaseDir(context, distro.id)
        if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
            val msg = "${distro.displayName} is not installed yet."
            onLog("[WORKSUITE:ERR] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val caps = supervisor.hardwareProbe.probe()
        val scriptOut = File(EntropicContracts.entropicRuntimeDir(context), "entropic-workstation-suite.sh")
        runCatching {
            context.assets.open("scripts/entropic-workstation-suite.sh").use { input ->
                scriptOut.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(scriptOut.absolutePath, 0x1ED)
        }.onFailure { err ->
            val msg = "Failed staging workstation installer: ${err.message}"
            onLog("[WORKSUITE:ERR] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }

        onStageProgress(1, 5, "Preparing ${distro.displayName} Workstation Suite")
        val synth = synthGenerator.generateAll(
            config = cfg,
            safeGraphicsOverride = true,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver
        )
        val env = mapOf(
            "ENTROPIC_DISTRO_ID" to distro.id,
            "ENTROPIC_DE" to cfg.deFlavor.wireValue,
            "ENTROPIC_USER" to "entropic"
        )
        val result = supervisor.runHeadlessCommand(
            distroId = distro.id,
            rootfsDir = baseDir,
            engine = RuntimeEngine.PROOT,
            synth = synth,
            extraEnv = env,
            command = listOf("/bin/sh", "/tmp/entropic/entropic-workstation-suite.sh"),
            workDir = "/root"
        ) { line ->
            onLog(line)
            parseStageMarker(line)?.let { (st, tot, label) ->
                onStageProgress(st, tot, label)
            }
        }
        if (result.exitCode == 0) {
            DeployOutcome(true, distro.id, "Workstation Suite installed cleanly for ${distro.displayName}.")
        } else {
            DeployOutcome(false, distro.id, "Workstation Suite exited with code ${result.exitCode}.")
        }
    }

    suspend fun applyGuiTierInPlace(
        distro: DistroDefinition,
        targetTier: com.entropic.linux.data.GuiTier,
        onLog: (String) -> Unit,
        onStageProgress: (Int, Int, String) -> Unit
    ): DeployOutcome = withContext(Dispatchers.IO) {
        if (EntropicContracts.isDistroLive(context, distro.id)) {
            val msg = "Stop ${distro.displayName} before switching its GUI skin in-place."
            onLog("[GUI:WARN] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        val baseDir = EntropicContracts.distroBaseDir(context, distro.id)
        if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
            val msg = "${distro.displayName} is not deployed yet."
            onLog("[GUI:ERR] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        val caps = supervisor.hardwareProbe.probe()
        val elig = com.entropic.linux.runtime.GuiTierSelector.evaluate(caps, distro)
        if (targetTier == com.entropic.linux.data.GuiTier.FAT && !elig.fatClassAEligible) {
            return@withContext DeployOutcome(false, distro.id, elig.autoThinReason)
        }
        val wmSafe = (targetTier != com.entropic.linux.data.GuiTier.FAT) || !elig.fatClassBEligible
        val effectiveFatClass = if (targetTier == com.entropic.linux.data.GuiTier.FAT && !wmSafe) distro.fatGuiClass else "A"
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)

        val rtDir = EntropicContracts.entropicRuntimeDir(context)
        // R7-34: same per-distro staging as the deploy path — see the comment there.
        val hookOut = File(rtDir, "distro-hook-${distro.id}.sh")
        runCatching { hookOut.delete() }
        runCatching {
            context.assets.open("scripts/distro-hooks/${distro.id}.sh").use { input ->
                hookOut.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(hookOut.absolutePath, 0x1ED)
        }

        val switcherScript = File(rtDir, "entropic-fatgui-apply.sh")
        runCatching {
            context.assets.open("scripts/entropic-fatgui-apply.sh").use { input ->
                switcherScript.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(switcherScript.absolutePath, 0x1ED)
        }.onFailure { err ->
            val msg = "Failed staging entropic-fatgui-apply.sh: ${err.message}"
            onLog("[GUI:ERR] $msg")
            return@withContext DeployOutcome(false, distro.id, msg)
        }
        DatumOverlayManager.stageThemeSyncScript(context, rtDir)
        val overlayResult = supervisor.datumOverlayManager.ensureInstalled(baseDir, onLog)
        if (!overlayResult.ok) {
            onLog("[DATUM:WARN] ${overlayResult.detail}")
        }

        onStageProgress(1, 2, "Applying ${targetTier.displayLabel} on ${distro.displayName}")
        val synth = synthGenerator.generateAll(
            config = cfg.copy(guiTier = targetTier, guiWmSafe = wmSafe),
            safeGraphicsOverride = true,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver
        )
        val env = mapOf(
            "ENTROPIC_DISTRO_ID" to distro.id,
            "ENTROPIC_DE" to cfg.deFlavor.wireValue,
            "ENTROPIC_USER" to "entropic",
            "ENTROPIC_GUI_TIER" to targetTier.wireValue,
            "ENTROPIC_FAT_CLASS" to effectiveFatClass,
            "ENTROPIC_GUI_WM_SAFE" to if (wmSafe) "1" else "0"
        )
        val result = supervisor.runHeadlessCommand(
            distroId = distro.id,
            rootfsDir = baseDir,
            engine = RuntimeEngine.PROOT,
            synth = synth,
            extraEnv = env,
            command = listOf("/bin/sh", "/tmp/entropic/entropic-fatgui-apply.sh"),
            workDir = "/root"
        ) { line ->
            onLog(line)
            parseStageMarker(line)?.let { (st, tot, label) ->
                onStageProgress(st, tot, label)
            }
        }
        if (result.exitCode == 0) {
            val resetDriver = if (targetTier == com.entropic.linux.data.GuiTier.ENTROPIC && !cfg.displayDriver.isWayland) {
                com.entropic.linux.data.DisplayDriver.AUTO
            } else if (targetTier != com.entropic.linux.data.GuiTier.ENTROPIC && cfg.displayDriver.isWayland) {
                com.entropic.linux.data.DisplayDriver.AUTO
            } else {
                cfg.displayDriver
            }
            val updatedCfg = cfg.copy(
                guiTier = targetTier,
                guiWmSafe = wmSafe,
                displayDriver = resetDriver,
                latchedDisplayDriver = null
            )
            val driverScorecard = com.entropic.linux.runtime.DisplayDriverSelector.probeAndSelect(
                context = context,
                distro = distro,
                cfg = updatedCfg,
                caps = caps,
                effectivePipe = if (distro.libc.equals("musl", ignoreCase = true)) GpuPipe.SOFTWARE else (updatedCfg.latchedPipe ?: updatedCfg.gpuPipe),
                onLog = onLog
            )
            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(
                    guiTier = targetTier,
                    guiWmSafe = wmSafe,
                    displayDriver = resetDriver,
                    latchedDisplayDriver = driverScorecard.selected,
                    displayDriverSummary = driverScorecard.summary
                )
            }
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            DeployOutcome(true, distro.id, "Switched ${distro.displayName} to ${targetTier.displayLabel} (${driverScorecard.selected.displayLabel}, /home/entropic preserved).")
        } else {
            DeployOutcome(false, distro.id, "In-place GUI switch exited with code ${result.exitCode}.")
        }
    }

    private fun isValidSha256(digest: String?): Boolean {
        val hex = digest?.trim()?.lowercase() ?: return false
        return hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun verifyArchiveDigest(
        archive: File,
        expectedSha256: String?,
        label: String,
        isLocalFile: Boolean,
        onLog: (String) -> Unit
    ): Boolean {
        if (!archive.isFile) {
            onLog("[VERIFY:ERR] Missing $label archive: ${archive.name}")
            return false
        }
        if (isLocalFile) {
            val localHash = runCatching { sha256Hex(archive) }.getOrDefault("unavailable")
            onLog("[VERIFY] User-selected local $label archive (${archive.name}, sha256=${localHash.take(16)}...).")
            return true
        }
        if (!isValidSha256(expectedSha256)) {
            runCatching { archive.delete() }
            onLog("[VERIFY:ERR] Refusing unverified remote $label archive (${archive.name}): no published SHA-256 digest.")
            return false
        }
        onLog("[VERIFY] Computing SHA-256 for $label (${archive.name})...")
        val actual = sha256Hex(archive)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            runCatching { archive.delete() }
            onLog("[VERIFY:ERR] SHA-256 mismatch for $label! Expected=${expectedSha256.orEmpty().take(16)}..., actual=${actual.take(16)}...")
            return false
        }
        onLog("[VERIFY] $label SHA-256 verified (${actual.take(16)}...).")
        return true
    }

    private fun acquireVerifiedDriverArchive(
        urlOrPath: String,
        isLocalFile: Boolean,
        expectedSha256: String?,
        cacheFile: File,
        label: String,
        onLog: (String) -> Unit
    ): File? {
        if (isLocalFile) {
            val local = File(urlOrPath)
            return if (verifyArchiveDigest(local, null, label, isLocalFile = true, onLog = onLog)) local else null
        }
        if (!isValidSha256(expectedSha256)) {
            onLog("[VERIFY:ERR] Skipping remote $label driver (${cacheFile.name}): no published SHA-256 digest.")
            return null
        }
        val cacheValid = cacheFile.isFile && cacheFile.length() > 0L &&
            runCatching { sha256Hex(cacheFile).equals(expectedSha256, ignoreCase = true) }.getOrDefault(false)
        if (cacheValid) {
            onLog("[CACHE] Reusing verified $label archive ${cacheFile.name}")
            return cacheFile
        }
        val dlOk = runCatching {
            downloadResumable(urlOrPath, cacheFile, label, expectedSha256, onLog)
            true
        }.onFailure { err ->
            onLog("[VAULT:ERR] $label download failed: ${err.message}")
        }.getOrDefault(false)
        if (!dlOk) return null
        return if (verifyArchiveDigest(cacheFile, expectedSha256, label, isLocalFile = false, onLog = onLog)) {
            cacheFile
        } else {
            null
        }
    }

    private fun sha256OfString(value: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun downloadResumable(
        url: String,
        dest: File,
        label: String,
        expectedSha256: String? = null,
        onLog: (String) -> Unit
    ) {
        val parent = dest.parentFile ?: error("Missing parent directory for ${dest.name}")
        val buildKey = sha256OfString("$url|${expectedSha256?.trim()?.lowercase().orEmpty()}").take(16)
        val partFile = File(parent, "${dest.name}.$buildKey.part")
        val etagFile = File(parent, "${dest.name}.$buildKey.etag")

        // Purge any legacy or older-build partial files for this destination so a newer build
        // can never append onto stale bytes from a previous release.
        parent.list()?.forEach { name ->
            val isStaleLegacy = name == "${dest.name}.part"
            val isStalePart = name.startsWith("${dest.name}.") &&
                (name.endsWith(".part") || name.endsWith(".etag")) &&
                name != partFile.name &&
                name != etagFile.name
            // A concurrent download of this same asset under a different build key (a
            // registry re-resolution) writes its own live .part — deleting "stale" files
            // by name alone killed it mid-write. Only purge part files whose last write
            // is older than the in-flight threshold.
            val staleAgeOk = runCatching {
                (System.currentTimeMillis() - File(parent, name).lastModified()) > 10L * 60L * 1000L
            }.getOrDefault(true)
            if ((isStaleLegacy || isStalePart) && staleAgeOk) {
                runCatching { File(parent, name).delete() }
            }
        }

        for (attempt in 1..2) {
            var existingBytes = if (partFile.isFile) partFile.length() else 0L
            val savedValidator = if (existingBytes > 0L && etagFile.isFile) {
                runCatching { etagFile.readText().trim() }.getOrNull()?.takeIf { it.isNotBlank() }
            } else null

            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "EntropicLinux/1.0.0 (Android; arm64-v8a)")
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
                if (savedValidator != null) {
                    reqBuilder.header("If-Range", savedValidator)
                }
                onLog("[DL:$label] Resuming build $buildKey from ${existingBytes / (1024 * 1024)} MB -> $url")
            } else {
                onLog("[DL:$label] Downloading build $buildKey -> $url")
            }

            var retryFresh = false
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 416) {
                    val contentRange = resp.header("Content-Range").orEmpty()
                    val remoteTotal = contentRange.substringAfter('/', "").toLongOrNull()
                    if (remoteTotal != null && remoteTotal == existingBytes && existingBytes > 0L) {
                        if (dest.exists()) dest.delete()
                        check(partFile.renameTo(dest)) { "Failed to finalize download ${dest.name}" }
                        runCatching { etagFile.delete() }
                        return
                    }
                    // Partial file size does not match remote length — discard and restart cleanly from byte 0.
                    runCatching { partFile.delete() }
                    runCatching { etagFile.delete() }
                    if (attempt < 2) {
                        onLog("[DL:$label] Partial size mismatch (HTTP 416); restarting fresh download.")
                        retryFresh = true
                        return@use
                    }
                    error("HTTP 416 downloading $label from $url")
                }
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code} downloading $label from $url")
                }
                val append = resp.code == 206 && existingBytes > 0L
                if (!append) {
                    existingBytes = 0L
                    val validator = resp.header("ETag")?.takeIf { it.isNotBlank() }
                        ?: resp.header("Last-Modified")?.takeIf { it.isNotBlank() }
                    if (validator != null) {
                        EntropicContracts.writeTextAtomic(etagFile, "$validator\n")
                    } else {
                        runCatching { etagFile.delete() }
                    }
                }

                val body = resp.body ?: error("Empty body for $url")
                val totalBytes = if (body.contentLength() > 0L) body.contentLength() + existingBytes else -1L
                var downloaded = existingBytes
                var lastLoggedPct = -10

                BufferedInputStream(body.byteStream(), 65536).use { input ->
                    FileOutputStream(partFile, append).use { output ->
                        val buf = ByteArray(65536)
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt()
                                if (pct >= lastLoggedPct + 10 || pct == 100) {
                                    lastLoggedPct = pct
                                    onLog("[DL:$label] $pct% (${downloaded / (1024 * 1024)} / ${totalBytes / (1024 * 1024)} MB)")
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }
            }
            if (!retryFresh) break
        }

        if (dest.exists()) dest.delete()
        check(partFile.renameTo(dest)) { "Failed to finalize download ${dest.name}" }
        runCatching { etagFile.delete() }
    }

    /**
     * Pre-extraction index scan rejecting absolute paths and `..` segments (E4). Applies to
     * local/unverified archives — user-imported rootfs and snapshot files, the only inputs not
     * covered by the remote SHA-256 gate — and mirrors the traversal policy already enforced by
     * repairBlockedHardlinks. Digest-verified remote rootfs archives skip the scan (its listing
     * pass costs a full decompression walk) by passing guardTraversal = false.
     */
    private fun findTraversalEntry(archive: File): String? {
        val listCmd = listOf(supervisor.bsdtarBin.absolutePath, "-tf", archive.absolutePath)
        val proc = runCatching { ProcessBuilder(listCmd).redirectErrorStream(true).start() }.getOrNull()
            ?: return null
        var offending: String? = null
        runCatching {
            proc.inputStream.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val entry = raw.trim()
                    if (entry.isEmpty()) continue
                    // Absolute / dot-dot members must be flagged on the ORIGINAL entry:
                    // the old form trimmed leading slashes FIRST, so norm.startsWith("/")
                    // could never fire and absolute-path members slipped past the guard.
                    // A bare "./" member is normal in rootfs tarballs and must NOT be flagged.
                    val stripped = entry.removePrefix("./")
                    val norm = stripped.trimStart('/')
                    if (entry.startsWith("/") || stripped.startsWith("/") ||
                        norm.split('/').any { it == ".." }
                    ) {
                        offending = entry
                        break
                    }
                }
            }
        }
        runCatching { proc.destroyForcibly() }
        return offending
    }

    private fun extractWithBsdtar(
        archive: File,
        destDir: File,
        onLog: (String) -> Unit,
        guardTraversal: Boolean = true
    ): Int {
        if (guardTraversal) {
            findTraversalEntry(archive)?.let { entry ->
                onLog("[EXTRACT:ERR] Archive ${archive.name} entry '$entry' escapes the extraction directory — refusing to extract.")
                return -1
            }
        }
        val cmd = listOf(
            supervisor.bsdtarBin.absolutePath,
            "--no-same-owner",
            "--no-same-permissions",
            "--exclude=dev/*",
            "-xf",
            archive.absolutePath,
            "-C",
            destDir.absolutePath
        )
        onLog("[EXTRACT] ${cmd.joinToString(" ")}")
        val deniedPaths = linkedSetOf<String>()
        val otherErrors = mutableListOf<String>()

        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (line.isNotBlank()) {
                    onLog("[EXTRACT] $line")
                    val m = CANT_CREATE_DENIED_REGEX.find(line)
                    if (m != null) {
                        val rel = m.groupValues[1].removePrefix("./").trimStart('/')
                        if (rel.isNotBlank()) deniedPaths += rel
                    } else if (!line.contains("Error exit delayed from previous errors", ignoreCase = true) &&
                        (line.contains("Can't ", ignoreCase = true) ||
                            line.contains("Failed ", ignoreCase = true) ||
                            line.contains("Damaged", ignoreCase = true) ||
                            line.contains("truncated", ignoreCase = true))
                    ) {
                        otherErrors += line
                    }
                }
            }
        }
        val exitCode = proc.waitFor()
        if (exitCode == 0) return 0

        if (deniedPaths.isNotEmpty() && otherErrors.isEmpty()) {
            return repairBlockedHardlinks(archive, destDir, deniedPaths, exitCode, onLog)
        }
        return exitCode
    }

    private fun repairBlockedHardlinks(
        archive: File,
        destDir: File,
        deniedPaths: Set<String>,
        originalExitCode: Int,
        onLog: (String) -> Unit
    ): Int {
        onLog("[EXTRACT:HARDLINK] ${deniedPaths.size} entry/entries hit Android link() restriction; scanning archive index...")
        val hardlinkTargets = mutableMapOf<String, String>()
        val listCmd = listOf(supervisor.bsdtarBin.absolutePath, "-tvf", archive.absolutePath)
        val listProc = ProcessBuilder(listCmd).redirectErrorStream(true).start()
        listProc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (!line.contains(" link to ")) return@forEach
                val targetRel = line.substringAfterLast(" link to ").trim().removePrefix("./").trimStart('/')
                val left = line.substringBeforeLast(" link to ").trimEnd()
                for (rel in deniedPaths) {
                    if (left.endsWith(" $rel") || left.endsWith(" ./$rel")) {
                        hardlinkTargets[rel] = targetRel
                    }
                }
            }
        }
        val listExit = listProc.waitFor()
        if (listExit != 0) {
            onLog("[EXTRACT:ERR] bsdtar -tvf failed (exit=$listExit)")
            return originalExitCode
        }

        val unresolved = deniedPaths.toMutableSet()
        repeat(5) {
            if (unresolved.isEmpty()) return@repeat
            var progressed = false
            for (linkRel in unresolved.toList()) {
                val targetRel = hardlinkTargets[linkRel] ?: continue
                if (linkRel.split('/').contains("..") || targetRel.split('/').contains("..")) continue
                val targetFile = File(destDir, targetRel)
                val destFile = File(destDir, linkRel)
                val st = runCatching { Os.lstat(targetFile.absolutePath) }.getOrNull() ?: continue

                destFile.parentFile?.let { parent ->
                    parent.mkdirs()
                    runCatching {
                        val pSt = Os.lstat(parent.absolutePath)
                        if ((pSt.st_mode and 0x80) == 0) {
                            Os.chmod(parent.absolutePath, (pSt.st_mode and 0x1FF) or 0xC0)
                        }
                    }
                }
                if (runCatching { Os.lstat(destFile.absolutePath) }.isSuccess) {
                    destFile.delete()
                }

                val ok = runCatching {
                    when {
                        OsConstants.S_ISLNK(st.st_mode) -> {
                            Os.symlink(Os.readlink(targetFile.absolutePath), destFile.absolutePath)
                            true
                        }
                        OsConstants.S_ISREG(st.st_mode) -> {
                            targetFile.copyTo(destFile, overwrite = true)
                            Os.chmod(destFile.absolutePath, st.st_mode and 0x1FF)
                            true
                        }
                        else -> false
                    }
                }.getOrDefault(false)

                if (ok) {
                    onLog("[EXTRACT:HARDLINK] Materialized $linkRel <- $targetRel")
                    unresolved.remove(linkRel)
                    progressed = true
                }
            }
            if (!progressed) return@repeat
        }

        if (unresolved.isEmpty()) {
            onLog("[EXTRACT:HARDLINK] All ${deniedPaths.size} hardlink(s) resolved cleanly.")
            return 0
        }
        unresolved.forEach { rel ->
            onLog("[EXTRACT:ERR] Unresolved entry: $rel (hardlinkTarget=${hardlinkTargets[rel]})")
        }
        return originalExitCode
    }

    private fun parseStageMarker(line: String): Triple<Int, Int, String>? {
        val match = STAGE_REGEX.find(line) ?: return null
        val cur = match.groupValues[1].toIntOrNull() ?: return null
        val tot = match.groupValues[2].toIntOrNull() ?: return null
        val label = match.groupValues[3].trim()
        return Triple(cur, tot, label)
    }

    private fun recordFailure(distro: DistroDefinition, msg: String) {
        prefs.updateDistroConfig(distro.id, distro.defaultDe) {
            it.copy(lastError = msg)
        }
    }

    companion object {
        private val CANT_CREATE_DENIED_REGEX = Regex("Can't create '([^']+)':[ ]*(Permission denied|Operation not permitted)")

        private val STAGE_REGEX = Regex("\\[ENTROPIC:STAGE\\s+(\\d+)/(\\d+)]\\s*(.*)")

        /* R14 (audit M-47): package-visible — DatumOverlayManager verifies the overlay's
         * internal MANIFEST.sha256 against the extracted files.
         * R15 (audit F-1): moved into the companion — the r14 call site
         * (DatumOverlayManager) invokes it as RootfsManager.sha256Hex(f), a static call
         * a member function cannot satisfy (unresolved reference; the module has not
         * compiled since a95738b). */
        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(65536)
                var n: Int
                while (fis.read(buf).also { n = it } != -1) {
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
