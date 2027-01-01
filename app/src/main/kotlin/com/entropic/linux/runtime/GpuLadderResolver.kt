package com.entropic.linux.runtime

import android.content.Context
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

sealed class ProbeVerdict {
    data class Held(val pipe: GpuPipe, val renderer: String) : ProbeVerdict()
    data class Failed(val pipe: GpuPipe, val reason: String) : ProbeVerdict()
}

data class ProbeAttempt(
    val pipe: GpuPipe,
    val passed: Boolean,
    val detail: String,
    val durationMs: Long
)

data class LadderResolution(
    val held: ProbeVerdict.Held,
    val attempts: List<ProbeAttempt>
)

class GpuLadderResolver(
    private val context: Context,
    private val prootBin: File,
    private val prootLoaderBin: File,
    private val vaultManager: GpuVaultManager
) {
    private val virglServerBin: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libvirglserver.so")

    val vtestSocketFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), ".virgl_test")

    suspend fun resolveAndLatch(
        distroId: String,
        abiKey: String,
        rootfsDir: File,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        blacklist: Set<GpuPipe>,
        preferredPipe: GpuPipe? = null,
        vaultSupported: Boolean = true,
        onLog: (String) -> Unit
    ): LadderResolution = withContext(Dispatchers.IO) {
        val attempts = mutableListOf<ProbeAttempt>()
        val probeOrder = if (preferredPipe != null && preferredPipe != GpuPipe.SOFTWARE) {
            listOf(preferredPipe) + GpuPipe.orderedByPriority.filter { it != preferredPipe }
        } else {
            GpuPipe.orderedByPriority
        }

        val gates = HardwareProbe(context).evaluateGpuGates(caps, abiKey, vaultManager, vaultSupported)
            .associateBy { it.pipe }

        for (pipe in probeOrder) {
            if (pipe == GpuPipe.SOFTWARE) {
                stopVirglDaemon()
                val floor = ProbeVerdict.Held(GpuPipe.SOFTWARE, "Compatibility 2D Mode (llvmpipe)")
                attempts += ProbeAttempt(pipe, true, floor.renderer, 0L)
                onLog("[LADDER] Landed on Compatibility 2D Mode (with hardware video support).")
                return@withContext LadderResolution(floor, attempts)
            }

            if (pipe in blacklist) {
                val msg = "Skipped (marked unstable on this device)"
                attempts += ProbeAttempt(pipe, false, msg, 0L)
                onLog("[LADDER] R${pipe.priorityRung} ${pipe.wireValue}: $msg")
                continue
            }

            val gate = gates[pipe]
            if (gate == null || !gate.unlocked) {
                val msg = gate?.blockerReason ?: "Unavailable on this device"
                attempts += ProbeAttempt(pipe, false, msg, 0L)
                onLog("[LADDER] R${pipe.priorityRung} ${pipe.wireValue}: LOCKED ($msg)")
                continue
            }

            val t0 = System.currentTimeMillis()
            val verdict = probeSinglePipe(distroId, abiKey, rootfsDir, cfg, caps, pipe, onLog)
            val dt = System.currentTimeMillis() - t0

            when (verdict) {
                is ProbeVerdict.Held -> {
                    attempts += ProbeAttempt(pipe, true, verdict.renderer, dt)
                    onLog("[LADDER:HELD] R${pipe.priorityRung} ${pipe.wireValue} in ${dt}ms -> ${verdict.renderer}")
                    return@withContext LadderResolution(verdict, attempts)
                }
                is ProbeVerdict.Failed -> {
                    attempts += ProbeAttempt(pipe, false, verdict.reason, dt)
                    onLog("[LADDER:FAIL] R${pipe.priorityRung} ${pipe.wireValue} (${dt}ms) -> ${verdict.reason}")
                    if (pipe.requiresVirglDaemon) stopVirglDaemon()
                }
            }
        }

        stopVirglDaemon()
        val floor = ProbeVerdict.Held(GpuPipe.SOFTWARE, "Compatibility 2D Mode (llvmpipe)")
        LadderResolution(floor, attempts)
    }

    fun buildPipeEnv(
        pipe: GpuPipe,
        abiKey: String,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        safeModeOverride: Boolean
    ): Map<String, String> {
        val effectivePipe = if (safeModeOverride) GpuPipe.SOFTWARE else pipe
        val env = linkedMapOf<String, String>()

        when (effectivePipe) {
            GpuPipe.TURNIP_ZINK -> {
                // Rung 1: Direct KGSL Turnip Vulkan + Zink OpenGL 4.6.
                // Never force TU_DEBUG=gmem (keeps SysMem bypass enabled for fast 2D/UI/Kopper passes).
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                env["GALLIUM_DRIVER"] = "zink"
                env["TU_DEBUG"] = "noconform"
                env["ZINK_DESCRIPTORS"] = "lazy"
                env["MESA_VK_WSI_PRESENT_MODE"] = "fifo"
                if (cfg.vkWsiSoftwarePresent) {
                    env["MESA_VK_WSI_DEBUG"] = "sw"
                }
                if (caps.oemProfile == OemProfile.SAMSUNG) {
                    env["FD_DEV_FEATURES"] = "enable_tp_ubwc_flag_hint=1"
                }
                applyVaultPaths(env, abiKey, "kgsl", listOf("freedreno", "turnip"))
            }
            GpuPipe.FREEDRENO -> {
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "kgsl"
                env["GALLIUM_DRIVER"] = "freedreno"
                env["MESA_GLTHREAD"] = "true"
                applyVaultPaths(env, abiKey, "kgsl", listOf("freedreno"))
            }
            GpuPipe.PANVK_ZINK -> {
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                env["GALLIUM_DRIVER"] = "zink"
                env["ZINK_DESCRIPTORS"] = "lazy"
                env["MESA_VK_WSI_PRESENT_MODE"] = "fifo"
                if (cfg.vkWsiSoftwarePresent) {
                    env["MESA_VK_WSI_DEBUG"] = "sw"
                }
                applyVaultPaths(env, abiKey, "panvk", listOf("panfrost", "panvk"))
            }
            GpuPipe.VENUS_ZINK -> {
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                env["GALLIUM_DRIVER"] = "zink"
                env["ZINK_DESCRIPTORS"] = "lazy"
                env["MESA_VK_WSI_PRESENT_MODE"] = "fifo"
                if (cfg.vkWsiSoftwarePresent) {
                    env["MESA_VK_WSI_DEBUG"] = "sw"
                }
                env["VTEST_SOCKET_NAME"] = "/tmp/entropic/.virgl_test"
                env["VK_ICD_FILENAMES"] = "/usr/share/vulkan/icd.d/virtio_icd.aarch64.json"
                env["VK_DRIVER_FILES"] = "/usr/share/vulkan/icd.d/virtio_icd.aarch64.json"
            }
            GpuPipe.VIRGL -> {
                env["GALLIUM_DRIVER"] = "virpipe"
                env["MESA_GL_VERSION_OVERRIDE"] = "4.3COMPAT"
                env["MESA_GLTHREAD"] = "true"
                env["VTEST_SOCKET_NAME"] = "/tmp/entropic/.virgl_test"
            }
            GpuPipe.SOFTWARE -> {
                env["LIBGL_ALWAYS_SOFTWARE"] = "1"
                env["GALLIUM_DRIVER"] = "llvmpipe"
                env["GSK_RENDERER"] = "cairo"
                env["QT_QUICK_BACKEND"] = "software"
                env["LP_NUM_THREADS"] = caps.perfCoreCount.coerceIn(1, 6).toString()
            }
        }

        if (cfg.dri3DisablePresentWaitFence && effectivePipe != GpuPipe.SOFTWARE) {
            env["MESA_DRI3_DISABLE_PRESENT_WAIT_FENCE"] = "1"
        }
        return env
    }

    private fun applyVaultPaths(
        env: MutableMap<String, String>,
        abiKey: String,
        vaultId: String,
        icdTokens: List<String>
    ) {
        val (libPath, driPath) = vaultManager.buildGuestLibPaths(abiKey, vaultId)
        if (libPath.isNotBlank()) env["LD_LIBRARY_PATH"] = libPath
        if (driPath.isNotBlank()) {
            env["LIBGL_DRIVERS_PATH"] = driPath
            env["LIBVA_DRIVERS_PATH"] = "$driPath:/usr/lib/aarch64-linux-gnu/dri"
        }
        val eglVendorDir = File(vaultManager.vaultDir(abiKey, vaultId), "usr/share/glvnd/egl_vendor.d")
        if (eglVendorDir.isDirectory) {
            env["__EGL_VENDOR_LIBRARY_DIRS"] =
                "${GpuVaultManager.GUEST_MOUNT_PATH}/usr/share/glvnd/egl_vendor.d:/usr/share/glvnd/egl_vendor.d"
        }
        vaultManager.findIcdJsonPath(abiKey, vaultId, icdTokens)?.let { icd ->
            env["VK_ICD_FILENAMES"] = icd
            env["VK_DRIVER_FILES"] = icd
        }
    }

    fun ensureVirglDaemonReady(
        venusMode: Boolean,
        timeoutMs: Long = 1200L,
        onLog: (String) -> Unit
    ): Boolean = synchronized(DAEMON_LOCK) {
        if (!virglServerBin.isFile || !virglServerBin.canExecute()) {
            onLog("[VTEST:WARN] libvirglserver.so not bundled.")
            return false
        }

        val currentProc = daemonProc
        if (currentProc != null && currentProc.isAlive && daemonVenusMode == venusMode && vtestSocketFile.exists()) {
            return true
        }

        stopVirglDaemonLocked()
        if (vtestSocketFile.exists()) vtestSocketFile.delete()

        val cmd = mutableListOf(virglServerBin.absolutePath)
        if (venusMode) cmd += "--venus"
        cmd += listOf(
            "--no-fork",
            "--multi-clients",
            "--use-egl-surfaceless",
            "--use-gles",
            "--socket-path=${vtestSocketFile.absolutePath}"
        )

        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["TMPDIR"] = EntropicContracts.sharedTmpDir(context).absolutePath

        val proc = runCatching { pb.start() }.getOrElse { err ->
            onLog("[VTEST:ERR] Failed spawning libvirglserver.so: ${err.message}")
            return false
        }
        daemonProc = proc
        daemonVenusMode = venusMode

        Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    lines.forEach { if (it.isNotBlank()) onLog("[VTEST] $it") }
                }
            }
        }, "entropic-vtest-log").apply { isDaemon = true; start() }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) {
                onLog("[VTEST:WARN] libvirglserver.so exited early (exit=${proc.exitValue()})")
                stopVirglDaemonLocked()
                return false
            }
            if (vtestSocketFile.exists()) {
                onLog("[VTEST] Ready (venus=$venusMode) at ${vtestSocketFile.name}")
                return true
            }
            try { Thread.sleep(40L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                stopVirglDaemonLocked()
                return false
            }
        }

        onLog("[VTEST:WARN] Socket did not appear within ${timeoutMs}ms (venus=$venusMode).")
        stopVirglDaemonLocked()
        return false
    }

    fun stopVirglDaemon() = synchronized(DAEMON_LOCK) {
        stopVirglDaemonLocked()
    }

    /** True when a virgl daemon is currently up (probe uses this to decide daemon ownership). */
    fun isVirglDaemonAlive(): Boolean = synchronized(DAEMON_LOCK) {
        daemonProc?.isAlive == true && vtestSocketFile.exists()
    }

    private fun stopVirglDaemonLocked() {
        runCatching { daemonProc?.destroyForcibly() }
        daemonProc = null
        daemonVenusMode = null
        if (vtestSocketFile.exists()) vtestSocketFile.delete()
    }

    private fun probeSinglePipe(
        distroId: String,
        abiKey: String,
        rootfsDir: File,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        pipe: GpuPipe,
        onLog: (String) -> Unit
    ): ProbeVerdict {
        val env = buildPipeEnv(pipe, abiKey, cfg, caps, safeModeOverride = false)
        val vaultHostDir = pipe.vaultId?.let { vaultManager.vaultDir(abiKey, it) }

        val eglSurfacelessCmd =
            "eglinfo -p surfaceless -B 2>&1; RC=\$?; " +
                "if [ \$RC -ne 0 ]; then echo [FALLBACK:device]; eglinfo -p device -B 2>&1; exit \$?; fi; exit 0"

        return when (pipe) {
            GpuPipe.FREEDRENO -> runBoundedProbe(
                pipe, "eglinfo-freedreno", distroId, rootfsDir, vaultHostDir, bindMali = false,
                cfg = cfg, env = env,
                shellCmd = eglSurfacelessCmd,
                mustMatch = listOf("freedreno", "adreno", "fd5", "fd6", "fd7", "fd8", "kgsl"),
                mustNotMatch = COMMON_REJECT_TOKENS,
                onLog = onLog
            )
            GpuPipe.TURNIP_ZINK -> {
                val vk = runBoundedProbe(
                    pipe, "vulkaninfo-turnip", distroId, rootfsDir, vaultHostDir, bindMali = false,
                    cfg = cfg, env = env,
                    shellCmd = "VK_LOADER_DEBUG=error vulkaninfo --summary 2>&1",
                    mustMatch = listOf("turnip", "adreno"),
                    mustNotMatch = COMMON_REJECT_TOKENS,
                    onLog = onLog
                )
                if (vk is ProbeVerdict.Failed) return vk
                runBoundedProbe(
                    pipe, "eglinfo-zink", distroId, rootfsDir, vaultHostDir, bindMali = false,
                    cfg = cfg, env = env,
                    shellCmd = eglSurfacelessCmd,
                    mustMatch = listOf("zink"),
                    mustNotMatch = COMMON_REJECT_TOKENS,
                    onLog = onLog
                )
            }
            GpuPipe.PANVK_ZINK -> {
                val vk = runBoundedProbe(
                    pipe, "vulkaninfo-panvk", distroId, rootfsDir, vaultHostDir, bindMali = true,
                    cfg = cfg, env = env,
                    shellCmd = "VK_LOADER_DEBUG=error vulkaninfo --summary 2>&1",
                    mustMatch = listOf("mali", "panvk"),
                    mustNotMatch = COMMON_REJECT_TOKENS,
                    onLog = onLog
                )
                if (vk is ProbeVerdict.Failed) return vk
                runBoundedProbe(
                    pipe, "eglinfo-panvk-zink", distroId, rootfsDir, vaultHostDir, bindMali = true,
                    cfg = cfg, env = env,
                    shellCmd = eglSurfacelessCmd,
                    mustMatch = listOf("zink"),
                    mustNotMatch = COMMON_REJECT_TOKENS,
                    onLog = onLog
                )
            }
            GpuPipe.VENUS_ZINK -> {
                if (!ensureVirglDaemonReady(venusMode = true, timeoutMs = 1200L, onLog = onLog)) {
                    return ProbeVerdict.Failed(pipe, "Host vtest --venus daemon failed to start")
                }
                runBoundedProbe(
                    pipe, "vulkaninfo-venus", distroId, rootfsDir, null, bindMali = false,
                    cfg = cfg, env = env,
                    shellCmd = "VK_LOADER_DEBUG=error vulkaninfo --summary 2>&1",
                    mustMatch = listOf("venus", "virtio-gpu venus"),
                    mustNotMatch = COMMON_REJECT_TOKENS,
                    onLog = onLog
                )
            }
            GpuPipe.VIRGL -> {
                if (!ensureVirglDaemonReady(venusMode = false, timeoutMs = 1200L, onLog = onLog)) {
                    return ProbeVerdict.Failed(pipe, "Host vtest GLES daemon failed to start")
                }
                runBoundedProbe(
                    pipe, "eglinfo-virgl", distroId, rootfsDir, null, bindMali = false,
                    cfg = cfg, env = env,
                    shellCmd = eglSurfacelessCmd,
                    mustMatch = listOf("virgl"),
                    mustNotMatch = COMMON_REJECT_TOKENS,
                    onLog = onLog
                )
            }
            GpuPipe.SOFTWARE -> ProbeVerdict.Held(pipe, "llvmpipe")
        }
    }

    private fun runBoundedProbe(
        pipe: GpuPipe,
        phase: String,
        distroId: String,
        rootfsDir: File,
        vaultHostDir: File?,
        bindMali: Boolean,
        cfg: DistroRuntimeConfig,
        env: Map<String, String>,
        shellCmd: String,
        mustMatch: List<String>,
        mustNotMatch: List<String>,
        onLog: (String) -> Unit
    ): ProbeVerdict {
        if (!prootBin.isFile || !prootLoaderBin.isFile) {
            return ProbeVerdict.Failed(pipe, "[$phase] Missing PRoot binaries for probe")
        }

        val sharedTmp = EntropicContracts.sharedTmpDir(context)
        val prootTmp = File(sharedTmp, "proot-tmp").apply { mkdirs() }
        File(sharedTmp, "entropic/runtime").mkdirs()
        val devShmDir = File(context.filesDir, "runtime_shm").apply { mkdirs() }
        File(rootfsDir, "dev/shm").mkdirs()
        File(rootfsDir, "opt/entropic/gpu").mkdirs()

        val args = mutableListOf(
            prootBin.absolutePath,
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "${devShmDir.absolutePath}:/dev/shm",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${sharedTmp.absolutePath}:/tmp"
        )
        if (File("/dev/kgsl-3d0").exists()) {
            args += listOf("-b", "/dev/kgsl-3d0")
        }
        if (bindMali && File("/dev/mali0").exists()) {
            args += listOf("-b", "/dev/mali0")
        }
        if (vaultHostDir != null && vaultHostDir.isDirectory) {
            args += listOf("-b", "${vaultHostDir.absolutePath}:${GpuVaultManager.GUEST_MOUNT_PATH}")
        }
        args += listOf(
            "-w", "/root",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "LANG=C.UTF-8",
            "XDG_RUNTIME_DIR=/tmp/entropic/runtime",
            "EGL_LOG_LEVEL=warning",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        )
        env.forEach { (k, v) -> args += "$k=$v" }
        args += listOf("/bin/sh", "-c", shellCmd)

        val pb = ProcessBuilder(args).redirectErrorStream(true)
        val pEnv = pb.environment()
        pEnv.clear()
        pEnv["PROOT_LOADER"] = prootLoaderBin.absolutePath
        pEnv["PROOT_TMP_DIR"] = prootTmp.absolutePath
        pEnv["TMPDIR"] = sharedTmp.absolutePath
        if (cfg.prootNoSeccomp) {
            pEnv["PROOT_NO_SECCOMP"] = "1"
        }

        val proc = runCatching { pb.start() }.getOrElse { err ->
            return ProbeVerdict.Failed(pipe, "[$phase] Probe spawn error: ${err.message}")
        }

        val outBuf = StringBuffer()
        val reader = Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    lines.forEach { line ->
                        if (outBuf.length < 16384) {
                            outBuf.append(line).append('\n')
                        }
                    }
                }
            }
        }, "entropic-probe-${pipe.wireValue}").apply {
            isDaemon = true
            start()
        }

        val finished = proc.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            runCatching { proc.destroyForcibly() }
            dumpProbeOutput(pipe, phase, outBuf.toString(), onLog)
            return ProbeVerdict.Failed(pipe, "[$phase] Timed out (>${PROBE_TIMEOUT_MS}ms)")
        }
        runCatching { reader.join(250L) }

        val exitCode = proc.exitValue()
        val output = outBuf.toString()
        val lower = output.lowercase()

        if (exitCode != 0) {
            dumpProbeOutput(pipe, phase, output, onLog)
            val tail = output.trim().lines().lastOrNull { it.isNotBlank() }?.take(120).orEmpty()
            return ProbeVerdict.Failed(pipe, "[$phase] Exit $exitCode: $tail")
        }
        for (bad in mustNotMatch) {
            if (lower.contains(bad)) {
                dumpProbeOutput(pipe, phase, output, onLog)
                return ProbeVerdict.Failed(pipe, "[$phase] Fell back to '$bad'")
            }
        }
        val hit = mustMatch.firstOrNull { lower.contains(it) }
        if (hit == null) {
            dumpProbeOutput(pipe, phase, output, onLog)
            return ProbeVerdict.Failed(pipe, "[$phase] Hardware renderer did not match expected driver")
        }

        val linesTrimmed = output.lines().map { it.trim() }.filter { it.isNotBlank() }
        val summaryLine = (linesTrimmed.firstOrNull { l ->
            val ll = l.lowercase()
            (ll.contains("renderer") || ll.contains("devicename") || ll.contains("device name")) &&
                ll.contains(hit)
        } ?: linesTrimmed.firstOrNull { l ->
            val ll = l.lowercase()
            ll.contains("renderer") || ll.contains("devicename") || ll.contains("device name")
        } ?: linesTrimmed.firstOrNull { l ->
            l.lowercase().contains(hit)
        } ?: hit).take(110)

        return ProbeVerdict.Held(pipe, summaryLine)
    }

    private fun dumpProbeOutput(pipe: GpuPipe, phase: String, output: String, onLog: (String) -> Unit) {
        val lines = output.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) {
            onLog("[PROBE:OUT][${pipe.wireValue}/$phase] (no output)")
            return
        }
        lines.take(18).forEach { line ->
            onLog("[PROBE:OUT][${pipe.wireValue}/$phase] ${line.take(180)}")
        }
        if (lines.size > 18) {
            onLog("[PROBE:OUT][${pipe.wireValue}/$phase] ... (+${lines.size - 18} more lines)")
        }
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 2500L
        private val DAEMON_LOCK = Any()
        private var daemonProc: Process? = null
        private var daemonVenusMode: Boolean? = null

        private val COMMON_REJECT_TOKENS = listOf(
            "llvmpipe",
            "softpipe",
            "swrast",
            "permission denied",
            "eperm",
            "eacces",
            "operation not permitted"
        )
    }
}
