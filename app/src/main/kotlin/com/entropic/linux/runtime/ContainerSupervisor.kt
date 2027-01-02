package com.entropic.linux.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.MountTargetRoot
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

enum class UprootBinaryRole {
    ABSENT,
    GPU_DAEMON,
    CONTAINER_ENGINE
}

data class NativeRuntimeAvailability(
    val nativeLibDir: File,
    val hasUproot: Boolean,
    val uprootRole: UprootBinaryRole,
    val hasProot: Boolean,
    val hasProotLoader: Boolean,
    val hasBsdtar: Boolean,
    val hasBusybox: Boolean,
    val hasXlorie: Boolean,
    val hasVirglServer: Boolean
) {
    val canRunProot: Boolean get() = hasProot && hasProotLoader
    val canRunUprootContainer: Boolean get() = hasUproot && uprootRole == UprootBinaryRole.CONTAINER_ENGINE
}

data class CommandResult(
    val exitCode: Int,
    val engineUsed: RuntimeEngine,
    val outputTail: String
)

/**
 * Default watchdog budget for [runHeadlessCommand]. Long enough for the heaviest default-path
 * guests (floor-init distro bootstrap, workstation-suite full office installs) on slow
 * devices/networks; short probes always pass an explicit timeoutMs.
 */
private const val DEFAULT_COMMAND_TIMEOUT_MS = 45L * 60L * 1000L

class ContainerSupervisor(private val context: Context) {

    private val nativeDir: File
        get() = File(context.applicationInfo.nativeLibraryDir)

    val uprootBin: File get() = File(nativeDir, "libuproot.so")
    val prootBin: File get() = File(nativeDir, "libproot.so")
    val prootLoaderBin: File get() = File(nativeDir, "libproot-loader.so")
    val bsdtarBin: File get() = File(nativeDir, "libbsdtar.so")
    val busyboxBin: File get() = File(nativeDir, "libbusybox.so")
    val hwcLib: File get() = File(nativeDir, "libentropic_hwc.so")
    val xlorieLib: File get() = hwcLib
    val virglServerBin: File get() = File(nativeDir, "libvirglserver.so")

    companion object {
        @Volatile
        private var processWideUprootRole: UprootBinaryRole? = null
    }

    val hardwareProbe: HardwareProbe = HardwareProbe(context)
    val vaultManager: GpuVaultManager = GpuVaultManager(context, bsdtarBin)
    val datumOverlayManager: com.entropic.linux.deploy.DatumOverlayManager =
        com.entropic.linux.deploy.DatumOverlayManager(context, bsdtarBin)
    val ladderResolver: GpuLadderResolver = GpuLadderResolver(context, prootBin, prootLoaderBin, vaultManager)

    // Process-wide cache: ConsoleActivity prefetches this on a background coroutine at
    // onCreate, so the Settings pane render never has to fork+wait (up to 1.5s on the UI
    // thread) for the `uproot --help` probe on first open.
    @Volatile
    private var cachedUprootRole: UprootBinaryRole? = null

    fun detectUprootRole(): UprootBinaryRole {
        cachedUprootRole?.let { return it }
        processWideUprootRole?.let { return it }
        if (!uprootBin.isFile || !uprootBin.canExecute()) {
            return UprootBinaryRole.ABSENT.also { cachedUprootRole = it }
        }
        val role = runCatching {
            val proc = ProcessBuilder(uprootBin.absolutePath, "--help")
                .redirectErrorStream(true)
                .start()
            val done = proc.waitFor(1500L, TimeUnit.MILLISECONDS)
            if (!done) {
                proc.destroyForcibly()
                UprootBinaryRole.CONTAINER_ENGINE
            } else {
                val out = proc.inputStream.bufferedReader().use { it.readText() }
                if (out.contains("uproot-gpud", ignoreCase = true) || out.contains("--probe-soc", ignoreCase = true)) {
                    UprootBinaryRole.GPU_DAEMON
                } else {
                    UprootBinaryRole.CONTAINER_ENGINE
                }
            }
        }.getOrDefault(UprootBinaryRole.ABSENT)
        cachedUprootRole = role
        processWideUprootRole = role
        return role
    }

    fun inspectNativeBinaries(): NativeRuntimeAvailability {
        val uExec = uprootBin.isFile && uprootBin.canExecute()
        val role = if (uExec) detectUprootRole() else UprootBinaryRole.ABSENT
        return NativeRuntimeAvailability(
            nativeLibDir = nativeDir,
            hasUproot = uExec,
            uprootRole = role,
            hasProot = prootBin.isFile && prootBin.canExecute(),
            hasProotLoader = prootLoaderBin.isFile && prootLoaderBin.canExecute(),
            hasBsdtar = bsdtarBin.isFile && bsdtarBin.canExecute(),
            hasBusybox = busyboxBin.isFile && busyboxBin.canExecute(),
            hasXlorie = hwcLib.isFile,
            hasVirglServer = virglServerBin.isFile && virglServerBin.canExecute()
        )
    }

    fun resolveEffectiveEngine(
        requested: RuntimeEngine,
        uprootVerified: Boolean,
        forceProot: Boolean
    ): RuntimeEngine {
        val avail = inspectNativeBinaries()
        if (forceProot) return RuntimeEngine.PROOT
        if (requested == RuntimeEngine.UPROOT && uprootVerified && avail.canRunUprootContainer) {
            return RuntimeEngine.UPROOT
        }
        return RuntimeEngine.PROOT
    }

    suspend fun probeUprootCompatibility(
        distroId: String,
        config: DistroRuntimeConfig,
        synth: SynthMountFiles,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val role = detectUprootRole()
        when (role) {
            UprootBinaryRole.ABSENT -> {
                onLog("[PROBE] Fast engine not bundled; using Standard Engine (PRoot).")
                return@withContext false
            }
            UprootBinaryRole.GPU_DAEMON -> {
                onLog("[PROBE] Bundled libuproot.so is uproot-gpud (GPU helper, not a container engine); keeping Standard Engine (PRoot).")
                return@withContext false
            }
            UprootBinaryRole.CONTAINER_ENGINE -> Unit
        }

        onLog("[PROBE] Checking uProot compatibility on ${Build.MODEL}...")
        val probeCmd = listOf(
            "/bin/sh",
            "-c",
            "uname -m >/dev/null && stat /etc/os-release >/dev/null && echo ENTROPIC_UPROOT_OK"
        )
        val pb = buildContainerProcess(
            distroId = distroId,
            rootfsDir = EntropicContracts.distroBaseDir(context, distroId),
            upperDir = if (config.useOverlayUpper) EntropicContracts.distroUpperDir(context, distroId) else null,
            engine = RuntimeEngine.UPROOT,
            synth = synth,
            activePipe = GpuPipe.SOFTWARE,
            abiKey = "",
            prootNoSeccomp = config.prootNoSeccomp,
            extraEnv = emptyMap(),
            command = probeCmd,
            workDir = "/root"
        )

        return@withContext runCatching {
            val proc = pb.start()
            val finished = proc.waitFor(3500L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                onLog("[PROBE:WARN] uProot check timed out; keeping PRoot.")
                return@runCatching false
            }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val ok = proc.exitValue() == 0 && out.contains("ENTROPIC_UPROOT_OK")
            if (ok) {
                onLog("[PROBE] uProot verified on ${Build.MODEL}.")
            } else {
                onLog("[PROBE:WARN] uProot check exited ${proc.exitValue()}; keeping PRoot.")
                out.trim().lines().filter { it.isNotBlank() }.take(6).forEach { l ->
                    onLog("[PROBE:OUT][uproot] ${l.take(180)}")
                }
            }
            ok
        }.getOrElse { err ->
            onLog("[PROBE:WARN] uProot launch error (${err.message}); keeping PRoot.")
            false
        }
    }

    suspend fun runHeadlessCommand(
        distroId: String,
        rootfsDir: File,
        engine: RuntimeEngine,
        synth: SynthMountFiles,
        extraEnv: Map<String, String>,
        command: List<String>,
        workDir: String = "/root",
        activePipe: GpuPipe = GpuPipe.SOFTWARE,
        abiKey: String = "",
        prootNoSeccomp: Boolean = false,
        includeUserMounts: Boolean = true,
        timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        onLine: (String) -> Unit
    ): CommandResult = withContext(Dispatchers.IO) {
        val safeEngine = if (engine == RuntimeEngine.UPROOT && detectUprootRole() != UprootBinaryRole.CONTAINER_ENGINE) {
            RuntimeEngine.PROOT
        } else {
            engine
        }
        val nodeRt = EntropicContracts.nodeRuntimeDir(context, distroId)
        val liveX11Sock = File(nodeRt, XlorieBridge.SOCKET_FILE_NAME)
        val liveWlSock = File(nodeRt, "wayland-0")
        val attachToHydrant = EntropicContracts.isDistroLive(context, distroId) &&
            (liveX11Sock.exists() || liveWlSock.exists())
        val effectiveEnv = if (attachToHydrant) {
            val dispNum = EntropicContracts.displaySlotFor(context, distroId)
            val merged = LinkedHashMap<String, String>(extraEnv)
            merged.putIfAbsent("XDG_RUNTIME_DIR", "/tmp/entropic")
            if (liveWlSock.exists()) {
                merged.putIfAbsent("WAYLAND_DISPLAY", "wayland-0")
            }
            val x11UnixSock = File(File(EntropicContracts.nodeTmpDir(context, distroId), ".X11-unix"), "X$dispNum")
            if (liveX11Sock.exists() || x11UnixSock.exists()) {
                merged.putIfAbsent("DISPLAY", ":$dispNum")
                merged.putIfAbsent("ENTROPIC_DISPLAY_NUM", dispNum.toString())
            }
            val dbusSock = File(nodeRt, "dbus-session.sock")
            if (dbusSock.exists()) {
                merged.putIfAbsent("DBUS_SESSION_BUS_ADDRESS", "unix:path=/tmp/entropic/dbus-session.sock")
            }
            merged
        } else {
            extraEnv
        }
        val pb = buildContainerProcess(
            distroId = distroId,
            rootfsDir = rootfsDir,
            upperDir = null,
            engine = safeEngine,
            synth = synth,
            activePipe = activePipe,
            abiKey = abiKey,
            prootNoSeccomp = prootNoSeccomp,
            extraEnv = effectiveEnv,
            command = command,
            workDir = workDir,
            isolatedHydrant = attachToHydrant,
            includeUserMounts = includeUserMounts
        )

        val proc = pb.start()
        // R7-30: close the child's stdin immediately — this path runs non-interactive
        // /bin/sh -c commands (the Console shell box), never feeds input, and no redirect
        // was configured: a command that READS stdin (`cat`, `ssh`, `sudo -S`) blocked on
        // an open-but-never-written pipe until the 45-minute watchdog killed it. An
        // explicit EOF lets such commands fail/exit immediately instead.
        runCatching { proc.outputStream.close() }
        // Bounded watchdog: a hung guest command (package-manager lock, stalled network) must
        // never block the caller's coroutine forever — hard-kill the WHOLE TREE after
        // timeoutMs. Killing only the wrapper leaves the guest children (e.g. dpkg holding
        // /var/lib/dpkg/lock) reparented and running, poisoning every later install.
        val watchdog = Thread({
            runCatching { Thread.sleep(timeoutMs) }
            runCatching { if (proc.isAlive) HostProcessTree.killTreeForcibly(proc) }
        }, "entropic-cmd-watchdog").apply { isDaemon = true }
        watchdog.start()
        val tail = ArrayDeque<String>(80)
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val safeLine = line ?: continue
                if (tail.size >= 80) tail.removeFirst()
                tail.addLast(safeLine)
                onLine(safeLine)
            }
        }
        val code = proc.waitFor()
        watchdog.interrupt()
        CommandResult(
            exitCode = code,
            engineUsed = safeEngine,
            outputTail = tail.joinToString("\n")
        )
    }

    fun startDesktopSession(
        distroId: String,
        abiKey: String,
        config: DistroRuntimeConfig,
        engine: RuntimeEngine,
        synth: SynthMountFiles,
        activePipe: GpuPipe,
        launchMode: LaunchMode,
        safeGraphics: Boolean
    ): Process {
        val safeEngine = if (engine == RuntimeEngine.UPROOT && detectUprootRole() != UprootBinaryRole.CONTAINER_ENGINE) {
            RuntimeEngine.PROOT
        } else {
            engine
        }
        val baseDir = EntropicContracts.distroBaseDir(context, distroId)
        val upperDir = if (config.useOverlayUpper && safeEngine == RuntimeEngine.UPROOT) {
            EntropicContracts.distroUpperDir(context, distroId).apply { mkdirs() }
        } else {
            null
        }

        val nodeRuntime = EntropicContracts.nodeRuntimeDir(context, distroId).apply { mkdirs() }
        runCatching { datumOverlayManager.ensureInstalled(baseDir) }
        com.entropic.linux.deploy.DatumOverlayManager.stageThemeSyncScript(context, nodeRuntime)
        val entryScript = File(nodeRuntime, "entropic-session-entry.sh")
        context.assets.open("scripts/entropic-session-entry.sh").use { input ->
            entryScript.outputStream().use { output -> input.copyTo(output) }
        }
        runCatching { Os.chmod(entryScript.absolutePath, 0x1ED) }
        val presentdSrc = File(nodeRuntime, "entropic-presentd.c")
        context.assets.open("scripts/entropic-presentd.c").use { input ->
            presentdSrc.outputStream().use { output -> input.copyTo(output) }
        }
        val wlPresentdSrc = File(nodeRuntime, "entropic-wl-presentd.c")
        runCatching {
            context.assets.open("scripts/entropic-wl-presentd.c").use { input ->
                wlPresentdSrc.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val x11ShellSrc = File(nodeRuntime, "entropic-x11-shell.c")
        runCatching {
            context.assets.open("scripts/entropic-x11-shell.c").use { input ->
                x11ShellSrc.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val shmSrc = File(nodeRuntime, "entropic-shm-shim.c")
        context.assets.open("scripts/entropic-shm-shim.c").use { input ->
            shmSrc.outputStream().use { output -> input.copyTo(output) }
        }
        val v4l2Src = File(nodeRuntime, "entropic-v4l2-shim.c")
        context.assets.open("scripts/entropic-v4l2-shim.c").use { input ->
            v4l2Src.outputStream().use { output -> input.copyTo(output) }
        }
        val eglPresentSrc = File(nodeRuntime, "entropic-egl-present.c")
        runCatching {
            context.assets.open("scripts/entropic-egl-present.c").use { input ->
                eglPresentSrc.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val cubeBenchSrc = File(nodeRuntime, "entropic-cube-bench.c")
        runCatching {
            context.assets.open("scripts/entropic-cube-bench.c").use { input ->
                cubeBenchSrc.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val shadowOut = File(nodeRuntime, "entropic-systemd-shadow.sh")
        runCatching {
            context.assets.open("scripts/entropic-systemd-shadow.sh").use { input ->
                shadowOut.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(shadowOut.absolutePath, 0x1ED)
        }
        val vkLayerSrc = File(nodeRuntime, "entropic-vk-vram-layer.c")
        runCatching {
            context.assets.open("scripts/entropic-vk-vram-layer.c").use { input ->
                vkLayerSrc.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val initAdaptersDir = File(nodeRuntime, "init-adapters").apply { mkdirs() }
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
        val hookOut = File(nodeRuntime, "distro-hook.sh")
        runCatching { hookOut.delete() }
        runCatching {
            context.assets.open("scripts/distro-hooks/${distroId}.sh").use { input ->
                hookOut.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(hookOut.absolutePath, 0x1ED)
        }

        val webAuthFile = File(nodeRuntime, EntropicContracts.FILE_WEB_AUTH_TOKEN)
        if (launchMode == LaunchMode.HEADLESS_WEB) {
            val tokenBytes = ByteArray(32)
            java.security.SecureRandom().nextBytes(tokenBytes)
            val tokenHex = tokenBytes.joinToString("") { "%02x".format(it) }
            runCatching { webAuthFile.delete() }
            EntropicContracts.writeTextAtomic(webAuthFile, "$tokenHex\n")
            runCatching { Os.chmod(webAuthFile.absolutePath, 0x180) }
        } else {
            runCatching { webAuthFile.delete() }
        }

        val dispNum = EntropicContracts.displaySlotFor(context, distroId)
        val effectivePipe = if (safeGraphics) GpuPipe.SOFTWARE else activePipe
        // R15 (audit F-6): the fat CLASS was only ever exported into deploy-time
        // processes (floor-init / fatgui-apply env in RootfsManager) — at session
        // runtime the elementary hook always saw the :-A default, so the M-25
        // ENTROPIC_PREFERRED_WM=gala failover could never engage. The class is a
        // static per-distro registry property; stamp it into every session.
        val fatClass = runCatching {
            com.entropic.linux.data.DistroCatalog(context).findById(distroId)?.fatGuiClass
        }.getOrNull().orEmpty().ifBlank { "A" }
        val env = mapOf(
            "ENTROPIC_DISTRO_ID" to distroId,
            "ENTROPIC_DE" to config.deFlavor.wireValue,
            "ENTROPIC_GUI_TIER" to config.guiTier.wireValue,
            "ENTROPIC_GUI_WM_SAFE" to if (config.guiWmSafe) "1" else "0",
            "ENTROPIC_FAT_CLASS" to fatClass,
            "ENTROPIC_VRAM_ENFORCEMENT" to config.vramEnforcement.wireValue,
            "ENTROPIC_USER" to "entropic",
            "ENTROPIC_LAUNCH_MODE" to launchMode.wireValue,
            "ENTROPIC_ACTIVE_PIPE" to effectivePipe.wireValue,
            "ENTROPIC_SAFE_GRAPHICS" to if (effectivePipe == GpuPipe.SOFTWARE) "1" else "0",
            "ENTROPIC_DISPLAY_NUM" to dispNum.toString(),
            "DISPLAY" to ":$dispNum"
        )

        val pb = buildContainerProcess(
            distroId = distroId,
            rootfsDir = baseDir,
            upperDir = upperDir,
            engine = safeEngine,
            synth = synth,
            activePipe = effectivePipe,
            abiKey = abiKey,
            prootNoSeccomp = config.prootNoSeccomp,
            extraEnv = env,
            command = listOf("/bin/sh", "/tmp/entropic/entropic-session-entry.sh"),
            workDir = "/home/entropic",
            isolatedHydrant = true
        )
        return pb.start()
    }

    /**
     * Launches a persistent, isolated guest bench worker bound strictly to this distro's nodeRuntimeDir
     * (so /tmp/entropic is always nodeRuntimeDir whether the distro desktop is running or offline).
     */
    fun startBenchWorkerProcess(
        distroId: String,
        rootfsDir: File,
        engine: RuntimeEngine,
        synth: SynthMountFiles,
        activePipe: GpuPipe,
        abiKey: String,
        prootNoSeccomp: Boolean,
        shellCommand: String
    ): Process {
        val safeEngine = if (engine == RuntimeEngine.UPROOT && detectUprootRole() != UprootBinaryRole.CONTAINER_ENGINE) {
            RuntimeEngine.PROOT
        } else {
            engine
        }
        val pb = buildContainerProcess(
            distroId = distroId,
            rootfsDir = rootfsDir,
            upperDir = null,
            engine = safeEngine,
            synth = synth,
            activePipe = activePipe,
            abiKey = abiKey,
            prootNoSeccomp = prootNoSeccomp,
            extraEnv = mapOf("ENTROPIC_GLOVEBOX_BYPASS" to "1"),
            command = listOf("/bin/sh", "-c", shellCommand),
            workDir = "/root",
            isolatedHydrant = true
        )
        return pb.start()
    }

    private fun buildContainerProcess(
        distroId: String,
        rootfsDir: File,
        upperDir: File?,
        engine: RuntimeEngine,
        synth: SynthMountFiles,
        activePipe: GpuPipe,
        abiKey: String,
        prootNoSeccomp: Boolean,
        extraEnv: Map<String, String>,
        command: List<String>,
        workDir: String,
        isolatedHydrant: Boolean = false,
        includeUserMounts: Boolean = true
    ): ProcessBuilder {
        val sharedTmp = if (isolatedHydrant) {
            EntropicContracts.nodeTmpDir(context, distroId).apply { mkdirs() }
        } else {
            EntropicContracts.sharedTmpDir(context).apply { mkdirs() }
        }
        val runtimeSubdir = if (isolatedHydrant) {
            EntropicContracts.nodeRuntimeDir(context, distroId).apply { mkdirs() }
        } else {
            EntropicContracts.entropicRuntimeDir(context).apply { mkdirs() }
        }
        val scratchDir = EntropicContracts.scratchDir(context, distroId).apply { mkdirs() }
        val prootTmp = File(sharedTmp, "proot-tmp").apply { mkdirs() }

        File(rootfsDir, "opt/entropic/gpu").mkdirs()
        File(rootfsDir, "dev/shm").mkdirs()
        File(rootfsDir, "var/tmp/entropic-cache").mkdirs()
        val devShmDir = if (isolatedHydrant) {
            EntropicContracts.nodeShmDir(context, distroId).apply { mkdirs() }
        } else {
            File(context.filesDir, "runtime_shm").apply { mkdirs() }
        }
        runCatching { Os.chmod(devShmDir.absolutePath, 0x3FF) }

        val binds = mutableListOf<String>()
        binds += "/dev"
        val camNode = File(runtimeSubdir, "video0_node").apply {
            if (!exists()) runCatching { createNewFile() }
        }
        binds += "${camNode.absolutePath}:/dev/video0"
        binds += "${devShmDir.absolutePath}:/dev/shm"
        binds += "/proc"
        binds += "/sys"

        if ((activePipe == GpuPipe.FREEDRENO || activePipe == GpuPipe.TURNIP_ZINK) && File("/dev/kgsl-3d0").exists()) {
            binds += "/dev/kgsl-3d0"
        }
        if (activePipe == GpuPipe.PANVK_ZINK && File("/dev/mali0").exists()) {
            binds += "/dev/mali0"
        }

        val vaultId = activePipe.vaultId
        if (vaultId != null && abiKey.isNotBlank() && vaultManager.isVaultReady(abiKey, vaultId)) {
            val hostVault = vaultManager.vaultDir(abiKey, vaultId)
            binds += "${hostVault.absolutePath}:${GpuVaultManager.GUEST_MOUNT_PATH}"
        }

        binds += "${synth.procStat.absolutePath}:/proc/stat"
        binds += "${synth.procLoadAvg.absolutePath}:/proc/loadavg"
        binds += "${synth.procUptime.absolutePath}:/proc/uptime"
        binds += "${synth.procMemInfo.absolutePath}:/proc/meminfo"
        binds += "${synth.resolvConf.absolutePath}:/etc/resolv.conf"
        binds += "${sharedTmp.absolutePath}:/tmp"
        if (isolatedHydrant && activePipe.requiresVirglDaemon && ladderResolver.vtestSocketFile.exists()) {
            binds += "${ladderResolver.vtestSocketFile.absolutePath}:/tmp/entropic/.virgl_test"
        }
        binds += "${scratchDir.absolutePath}:/var/tmp/entropic-cache"
        if (File("/sdcard").exists()) {
            binds += "/sdcard:/sdcard"
        }
        if (includeUserMounts) {
            runCatching {
                val cfgMounts = PrefsStore(context).getDistroConfig(distroId).customMounts
                for (rule in cfgMounts) {
                    val hostDir = File(rule.hostPath)
                    if (!hostDir.isDirectory || hostDir.absolutePath.contains(':')) continue
                    val safeName = rule.safeMountName().replace(':', '_')
                    val guestRel = if (rule.targetRoot == MountTargetRoot.HOME) "home/entropic/$safeName" else "mnt/$safeName"
                    val mountPoint = File(rootfsDir, guestRel)
                    val mpStat = runCatching { Os.lstat(mountPoint.absolutePath) }.getOrNull()
                    if (mpStat == null) {
                        mountPoint.mkdirs()
                    }
                    binds += "${hostDir.absolutePath}:/$guestRel"
                }
            }
        }

        val args = mutableListOf<String>()
        val pb = ProcessBuilder()
        val env = pb.environment()
        env.clear()
        env["LANG"] = "C.UTF-8"
        env["TERM"] = "xterm-256color"
        env["TMPDIR"] = sharedTmp.absolutePath

        if (engine == RuntimeEngine.UPROOT && detectUprootRole() == UprootBinaryRole.CONTAINER_ENGINE) {
            args += uprootBin.absolutePath
            args += "--rootfs"
            args += rootfsDir.absolutePath
            if (upperDir != null) {
                args += "--upper"
                args += upperDir.absolutePath
            }
            args += "--cwd"
            args += workDir
            binds.forEach { bind ->
                args += "-b"
                args += bind
            }
            args += "--"
        } else {
            require(prootBin.isFile && prootLoaderBin.isFile) {
                "Missing libproot.so or libproot-loader.so in ${nativeDir.absolutePath}."
            }
            env["PROOT_LOADER"] = prootLoaderBin.absolutePath
            env["PROOT_TMP_DIR"] = prootTmp.absolutePath
            if (prootNoSeccomp) {
                env["PROOT_NO_SECCOMP"] = "1"
            }

            args += prootBin.absolutePath
            args += "--kill-on-exit"
            args += "--link2symlink"
            args += "-0"
            args += "-r"
            args += rootfsDir.absolutePath
            binds.forEach { bind ->
                args += "-b"
                args += bind
            }
            args += "-w"
            args += workDir
        }

        args += "/usr/bin/env"
        args += "-i"
        args += "HOME=$workDir"
        args += "TERM=xterm-256color"
        args += "LANG=C.UTF-8"
        args += "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        extraEnv.forEach { (k, v) -> args += "$k=$v" }
        args += command

        pb.command(args)
        pb.redirectErrorStream(true)
        return pb
    }
}
