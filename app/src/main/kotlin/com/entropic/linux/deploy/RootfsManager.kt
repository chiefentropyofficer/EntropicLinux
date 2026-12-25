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

        val config = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val effectiveDe = if (caps.ramTier == RamTier.CONSTRAINED_LXQT || caps.ramTier == RamTier.HARD_BLOCK_LOW) {
            onLog("[PROBE] RAM tier '${caps.ramTier.label}' — locking default floor DE to LXQt + Openbox.")
            DesktopFlavor.LXQT
        } else {
            config.deFlavor
        }

        val cacheDir = EntropicContracts.cacheDirRoot(context)
        val stagingDir = EntropicContracts.distroStagingDir(context, distro.id)

        try {
            onStageProgress(1, 7, "Resolving rootfs & isolated GPU vaults")
            val artifacts = resolver.resolveArtifacts(distro, config, onLog).getOrElse { err ->
                val msg = "Artifact resolution failed: ${err.message}"
                onLog("[DEPLOY:ERR] $msg")
                recordFailure(distro, msg)
                return@withContext DeployOutcome(false, distro.id, msg)
            }

            onStageProgress(2, 7, "Acquiring rootfs (${artifacts.rootfsSourceLabel})")
            val rootfsArchive = if (artifacts.rootfsIsLocalFile) {
                File(artifacts.rootfsUrl)
            } else {
                val ext = if (artifacts.rootfsUrl.endsWith(".tar.gz", true)) "tar.gz" else "tar.xz"
                val dest = File(cacheDir, "${distro.id}-rootfs.$ext")
                val cacheValid = dest.isFile && dest.length() > 0L &&
                    !artifacts.rootfsSha256.isNullOrBlank() &&
                    sha256Hex(dest).equals(artifacts.rootfsSha256, ignoreCase = true)
                if (cacheValid) {
                    onLog("[CACHE] Reusing verified ${dest.name} (${dest.length() / (1024 * 1024)} MB)")
                } else {
                    downloadResumable(artifacts.rootfsUrl, dest, "rootfs", onLog)
                }
                dest
            }

            if (!artifacts.rootfsSha256.isNullOrBlank()) {
                onLog("[VERIFY] Computing SHA-256 for ${rootfsArchive.name}...")
                val actual = sha256Hex(rootfsArchive)
                if (!actual.equals(artifacts.rootfsSha256, ignoreCase = true)) {
                    rootfsArchive.delete()
                    val msg = "SHA-256 mismatch! Expected=${artifacts.rootfsSha256.take(16)}..., actual=${actual.take(16)}..."
                    onLog("[DEPLOY:ERR] $msg")
                    recordFailure(distro, msg)
                    return@withContext DeployOutcome(false, distro.id, msg)
                }
                onLog("[VERIFY] SHA-256 verified (${actual.take(16)}...).")
            } else {
                onLog("[VERIFY:WARN] No upstream SHA-256 available for local/direct archive; skipping digest check.")
            }

            onStageProgress(3, 7, "Installing isolated GPU driver vaults (never mutating /usr/lib)")
            var installedKgslTag = config.installedMesaTag
            var installedPanvkTag = config.installedPanvkTag

            val isMuslDistro = distro.libc.equals("musl", ignoreCase = true) || distro.mesaAbiKey == "musl_native"
            if (isMuslDistro) {
                onLog("[VAULT:musl] ${distro.displayName} uses musl libc — skipping glibc GPU vault (native musl Mesa/Turnip used instead).")
            } else {
                val kgslAlreadyReady = config.localMesaPath.isBlank() &&
                    !artifacts.mesaTag.isNullOrBlank() &&
                    supervisor.vaultManager.isVaultReady(distro.mesaAbiKey, "kgsl") &&
                    supervisor.vaultManager.getVaultTag(distro.mesaAbiKey, "kgsl") == artifacts.mesaTag
                if (kgslAlreadyReady) {
                    installedKgslTag = artifacts.mesaTag.ifBlank { installedKgslTag }
                    onLog("[VAULT:kgsl] Already installed (${artifacts.mesaTag}); skipping re-download.")
                } else if (!artifacts.mesaUrl.isNullOrBlank() && (caps.kgslExists || config.localMesaPath.isNotBlank())) {
                    val kgslArchive = if (artifacts.mesaIsLocalFile) {
                        File(artifacts.mesaUrl)
                    } else {
                        val dest = File(cacheDir, artifacts.mesaAssetName ?: "${distro.mesaAbiKey}-kgsl.tar.gz")
                        runCatching { downloadResumable(artifacts.mesaUrl, dest, "kgsl", onLog); dest }.getOrNull()
                    }
                    val turnipArchive = if (!artifacts.turnipUrl.isNullOrBlank() && !artifacts.mesaIsLocalFile) {
                        val dest = File(cacheDir, artifacts.turnipAssetName ?: "${distro.mesaAbiKey}-turnip.tar.gz")
                        runCatching { downloadResumable(artifacts.turnipUrl, dest, "turnip", onLog); dest }.getOrNull()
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
                    val panvkArchive = if (artifacts.panvkIsLocalFile) {
                        File(artifacts.panvkUrl)
                    } else {
                        val dest = File(cacheDir, artifacts.panvkAssetName ?: "${distro.mesaAbiKey}-panvk.tar.gz")
                        runCatching { downloadResumable(artifacts.panvkUrl, dest, "panvk", onLog); dest }.getOrNull()
                    }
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
                stagingDir.deleteRecursively()
            }
            stagingDir.mkdirs()

            val extractCode = extractWithBsdtar(rootfsArchive, stagingDir, onLog)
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
            val hookOut = File(runtimeDir, "distro-hook.sh")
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
                "ENTROPIC_GUI_WM_SAFE" to if (config.guiWmSafe || effectiveFatClass != "B") "1" else "0"
            )

            val initResult = supervisor.runHeadlessCommand(
                distroId = distro.id,
                rootfsDir = stagingDir,
                engine = RuntimeEngine.PROOT,
                synth = synth,
                extraEnv = initEnv,
                command = listOf("/bin/sh", "/tmp/entropic/entropic-floor-init.sh"),
                workDir = "/root"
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

            if (oldBackup.exists()) oldBackup.deleteRecursively()
            if (baseDir.exists()) {
                check(baseDir.renameTo(oldBackup)) { "Failed to move existing base/ aside before promotion" }
            }
            if (!stagingDir.renameTo(baseDir)) {
                if (oldBackup.exists()) oldBackup.renameTo(baseDir)
                error("Atomic rename of .staging -> base/ failed")
            }
            oldBackup.deleteRecursively()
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
                    aliasEnabled = false,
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
            val msg = "Deployment exception: ${err.message}"
            onLog("[DEPLOY:ERR] $msg")
            recordFailure(distro, msg)
            DeployOutcome(false, distro.id, msg)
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

        val archive = File(cacheDir, hit.assetName)
        runCatching { downloadResumable(hit.downloadUrl, archive, vaultId, onLog) }.onFailure { err ->
            val msg = "Download failed: ${err.message}"
            onLog("[VAULT:ERR] $msg")
            return@withContext VaultInstallResult(false, vaultId, distro.mesaAbiKey, hit.tag, 0, msg)
        }

        val overlayFile = if (vaultId == "kgsl") {
            resolver.resolveDriverVaultOnly(distro, cfg, RegistryResolver.CHANNEL_TURNIP, onLog)
                .getOrNull()?.let { t ->
                    val dest = File(cacheDir, t.assetName)
                    runCatching { downloadResumable(t.downloadUrl, dest, "turnip", onLog); dest }.getOrNull()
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
            onLog("[WIPE] Removing rootfs, overlay, hydrant state, and scratch for ${distro.displayName}...")
            EntropicContracts.distroRootDir(context, distro.id).deleteRecursively()
            EntropicContracts.distroStagingDir(context, distro.id).deleteRecursively()
            EntropicContracts.scratchDir(context, distro.id).deleteRecursively()
            EntropicContracts.nodeBaseDir(context, distro.id).deleteRecursively()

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
            onLog("[WIPE] Completed cleanly for ${distro.displayName} (shared GPU vaults preserved).")
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            true
        }

    fun snapshotFileFor(distroId: String): File {
        val publicDir = File("/sdcard/Download/EntropicLinux")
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
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            onLog("[SNAPSHOT] Restoring ${srcFile.name} (${srcFile.length() / (1024L * 1024L)} MB) into staging...")
            val rc = extractWithBsdtar(srcFile, stagingDir, onLog)
            if (rc != 0 || !File(stagingDir, "etc/entropic/profile.conf").isFile) {
                stagingDir.deleteRecursively()
                onLog("[SNAPSHOT:ERR] Restore failed or archive missing etc/entropic/profile.conf (exit=$rc).")
                return@withContext false
            }
            val oldBackup = File(EntropicContracts.distroRootDir(context, distro.id), "base.old")
            if (oldBackup.exists()) oldBackup.deleteRecursively()
            baseDir.parentFile?.mkdirs()
            if (baseDir.exists()) baseDir.renameTo(oldBackup)
            if (!stagingDir.renameTo(baseDir)) {
                if (oldBackup.exists()) oldBackup.renameTo(baseDir)
                onLog("[SNAPSHOT:ERR] Failed to promote restored rootfs atomically.")
                return@withContext false
            }
            oldBackup.deleteRecursively()
            EntropicContracts.nodeBaseDir(context, distro.id).deleteRecursively()
            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(isDeployed = true, aliasEnabled = true, lastError = "")
            }
            aliasManager.syncAllAliases()
            onLog("[SNAPSHOT] Restored ${distro.displayName} cleanly.")
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            true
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
        val wmSafe = (targetTier == com.entropic.linux.data.GuiTier.THIN) || !elig.fatClassBEligible
        val effectiveFatClass = if (targetTier == com.entropic.linux.data.GuiTier.FAT && !wmSafe) distro.fatGuiClass else "A"
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)

        val rtDir = EntropicContracts.entropicRuntimeDir(context)
        val hookOut = File(rtDir, "distro-hook.sh")
        runCatching { hookOut.delete() }
        runCatching {
            context.assets.open("scripts/distro-hooks/${distro.id}.sh").use { input ->
                hookOut.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(hookOut.absolutePath, 0x1ED)
        }

        val switcherScript = File(rtDir, "entropic-gui-switch.sh")
        switcherScript.writeText(
            """
            #!/bin/sh
            set -eu
            UHOME="/home/${'$'}{ENTROPIC_USER:-entropic}"
            TIER="${'$'}{ENTROPIC_GUI_TIER:-thin}"
            if [ -f /etc/entropic/profile.conf ]; then
                if grep -q '^ENTROPIC_GUI_TIER=' /etc/entropic/profile.conf 2>/dev/null; then
                    sed -i "s|^ENTROPIC_GUI_TIER=.*|ENTROPIC_GUI_TIER=${'$'}{TIER}|" /etc/entropic/profile.conf || true
                else
                    printf 'ENTROPIC_GUI_TIER=%s\n' "${'$'}TIER" >> /etc/entropic/profile.conf
                fi
            fi
            if [ "${'$'}TIER" = "fat" ]; then
                printf '\n[ENTROPIC:STAGE 1/2] Applying Fat GUI beautification (%s, class=%s)\n' "${'$'}{ENTROPIC_DISTRO_ID:-unknown}" "${'$'}{ENTROPIC_FAT_CLASS:-A}"
                if command -v apt-get >/dev/null 2>&1; then
                    export DEBIAN_FRONTEND=noninteractive
                    apt-get update -y 2>/dev/null || true
                fi
                if [ -f /tmp/entropic/distro-hook.sh ]; then
                    . /tmp/entropic/distro-hook.sh || true
                    if command -v distro_post_deploy_beautify >/dev/null 2>&1; then
                        distro_post_deploy_beautify || printf '[FATGUI:WARN] Distro hook beautify reported warnings\n'
                    fi
                fi
                if ! command -v distro_post_deploy_beautify >/dev/null 2>&1; then
                    if command -v apt-get >/dev/null 2>&1; then
                        export DEBIAN_FRONTEND=noninteractive
                        apt-get update -y || printf '[FATGUI:WARN] apt-get update failed\n'
                        case "${'$'}{ENTROPIC_DISTRO_ID:-}" in
                            ubuntu_lts|ubuntu_rolling)
                                for _p in librsvg2-common yaru-theme-gtk yaru-theme-icon ubuntu-wallpapers fonts-ubuntu papirus-icon-theme plank; do
                                    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "${'$'}_p" || printf '[FATGUI:WARN] pkg failed: %s\n' "${'$'}_p"
                                done
                                ;;
                            *)
                                for _p in librsvg2-common arc-theme papirus-icon-theme xfce4-whiskermenu-plugin plank; do
                                    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "${'$'}_p" || printf '[FATGUI:WARN] pkg failed: %s\n' "${'$'}_p"
                                done
                                ;;
                        esac
                        apt-get clean 2>/dev/null || true
                    elif command -v apk >/dev/null 2>&1; then
                        apk add --no-cache librsvg adwaita-icon-theme papirus-icon-theme plank || printf '[FATGUI:WARN] apk FatGUI partial\n'
                    elif command -v xbps-install >/dev/null 2>&1; then
                        xbps-install -Sy librsvg void-artwork arc-theme papirus-icon-theme plank || printf '[FATGUI:WARN] xbps FatGUI partial\n'
                    elif command -v pacman >/dev/null 2>&1; then
                        pacman -Sy --noconfirm --needed librsvg arc-gtk-theme papirus-icon-theme plank || printf '[FATGUI:WARN] pacman FatGUI partial\n'
                    elif command -v dnf >/dev/null 2>&1; then
                        dnf install -y --setopt=install_weak_deps=False librsvg2 adwaita-icon-theme plank || printf '[FATGUI:WARN] dnf FatGUI partial\n'
                    elif command -v zypper >/dev/null 2>&1; then
                        zypper --non-interactive install --no-recommends librsvg-2-2 papirus-icon-theme plank || printf '[FATGUI:WARN] zypper FatGUI partial\n'
                    elif command -v emerge >/dev/null 2>&1; then
                        emerge --getbinpkgonly --noreplace x11-themes/arc-theme x11-themes/papirus-icon-theme || printf '[FATGUI:WARN] portage FatGUI partial\n'
                    elif command -v nix-env >/dev/null 2>&1; then
                        NIX_REMOTE=local nix-env -iA nixpkgs.arc-theme nixpkgs.papirus-icon-theme || printf '[FATGUI:WARN] nix FatGUI partial\n'
                    fi
                fi
                rm -f "${'$'}{UHOME}/.config/.entropic-"*-mate-* 2>/dev/null || true
                printf '\n[ENTROPIC:STAGE 2/2] Refreshing icon & font caches (/home/entropic preserved)\n'
                fc-cache -f >/dev/null 2>&1 || true
            else
                printf '\n[ENTROPIC:STAGE 1/2] Reverting to Lightweight Thin GUI (/home/entropic preserved)\n'
                rm -f "${'$'}{UHOME}/.config/autostart/entropic-plank.desktop" "${'$'}{UHOME}/.config/.entropic-"*-mate-* 2>/dev/null || true
                rm -f "${'$'}{UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml" "${'$'}{UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml" 2>/dev/null || true
                mkdir -p "${'$'}{UHOME}/.config/gtk-3.0" "${'$'}{UHOME}/.config/gtk-4.0" 2>/dev/null || true
                for _gd in "${'$'}{UHOME}/.config/gtk-3.0" "${'$'}{UHOME}/.config/gtk-4.0"; do
                    cat << 'EOFTHIN' > "${'$'}{_gd}/settings.ini"
[Settings]
gtk-theme-name=Adwaita
gtk-icon-theme-name=Adwaita
gtk-application-prefer-dark-theme=0
EOFTHIN
                done
                chown -R "${'$'}{ENTROPIC_USER:-entropic}:${'$'}{ENTROPIC_USER:-entropic}" "${'$'}{UHOME}/.config" 2>/dev/null || true
                printf '\n[ENTROPIC:STAGE 2/2] Lightweight Thin GUI floor active\n'
            fi
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(switcherScript.absolutePath, 0x1ED) }

        onStageProgress(1, 2, "Switching ${distro.displayName} to ${targetTier.displayLabel}")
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
            command = listOf("/bin/sh", "/tmp/entropic/entropic-gui-switch.sh"),
            workDir = "/root"
        ) { line ->
            onLog(line)
            parseStageMarker(line)?.let { (st, tot, label) ->
                onStageProgress(st, tot, label)
            }
        }
        if (result.exitCode == 0) {
            prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                it.copy(guiTier = targetTier, guiWmSafe = wmSafe)
            }
            com.entropic.linux.runtime.DistroStateHub.refreshNow(context)
            DeployOutcome(true, distro.id, "Switched ${distro.displayName} to ${targetTier.displayLabel} (/home/entropic preserved).")
        } else {
            DeployOutcome(false, distro.id, "In-place GUI switch exited with code ${result.exitCode}.")
        }
    }

    private fun downloadResumable(url: String, dest: File, label: String, onLog: (String) -> Unit) {
        val partFile = File(dest.parentFile, "${dest.name}.part")
        var existingBytes = if (partFile.isFile) partFile.length() else 0L

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "EntropicLinux/1.1 (Android; arm64-v8a)")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
            onLog("[DL:$label] Resuming from ${existingBytes / (1024 * 1024)} MB -> $url")
        } else {
            onLog("[DL:$label] Downloading -> $url")
        }

        http.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                partFile.renameTo(dest)
                return
            }
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code} downloading $label from $url")
            }
            val append = resp.code == 206 && existingBytes > 0L
            if (!append) existingBytes = 0L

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

        if (dest.exists()) dest.delete()
        check(partFile.renameTo(dest)) { "Failed to finalize download ${dest.name}" }
    }

    private fun extractWithBsdtar(archive: File, destDir: File, onLog: (String) -> Unit): Int {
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

    private fun sha256Hex(file: File): String {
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
    }
}
