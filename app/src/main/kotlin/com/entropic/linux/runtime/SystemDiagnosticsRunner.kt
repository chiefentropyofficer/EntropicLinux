package com.entropic.linux.runtime

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.view.Display
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import com.entropic.linux.deploy.PermissionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class DiagScope(val label: String, val shortTag: String) {
    FULL_ALL("Full System Check", "FULL"),
    HOST_HW("Phone Hardware", "HOST"),
    PROOT("Linux Engine", "PROOT"),
    UPROOT("Fast Engine", "UPROOT"),
    ROOTFS_DE("Installed System", "LINUX"),
    GPU("Graphics", "GPU"),
    AUDIO("Sound", "AUDIO"),
    VAAPI_VIDEO("Video Hardware", "VIDEO"),
    X11_DISPLAY("Display Bridge", "DISPLAY"),
    NET_IPC("Internet & DNS", "NET")
}

enum class FaultSeverity {
    BLOCKER,
    DEGRADED,
    INFO
}

enum class FaultCode {
    HOST_UNSUPPORTED_ABI,
    HOST_API_TOO_OLD,
    HOST_16K_PAGES,
    HOST_LOW_STORAGE,
    HOST_LOW_RAM_GUI,
    PERMISSIONS_MISSING,
    PROOT_MISSING,
    PROOT_EXEC_FAIL,
    PROOT_SECCOMP_TRAP,
    PROOT_SHM_UNWRITABLE,
    UPROOT_IS_GPUD,
    UPROOT_FAILED,
    LINUX_NOT_DEPLOYED,
    LINUX_DPKG_BROKEN,
    LINUX_LDD_MISSING,
    LINUX_TTYD_MISSING,
    GPU_KGSL_VAULT_MISSING,
    GPU_PANVK_VAULT_MISSING,
    // R6 minor: rung-numbered names (GPU_R1/R2_FAILED) were swapped vs the rungs that emit
    // them — renamed after the pipe each fault actually describes so the names cannot trap
    // future edits (FaultCodes are in-memory only; no persisted names exist).
    GPU_TURNIP_FAILED,
    GPU_FREEDRENO_FAILED,
    GPU_R2_ZINK_HIJACKED,
    GPU_R3_FAILED,
    GPU_VIRGL_NOT_BUNDLED,
    GPU_SOFTWARE_ONLY,
    AUDIO_MKFIFO_UNAVAILABLE,
    AUDIO_ASOUND_MISSING,
    VAAPI_DRIVER_MISSING,
    VAAPI_NO_HW_CODECS,
    NET_OFFLINE,
    NET_DNS_FAILED,
    OS_PHANTOM_KILL_REPEAT
}

data class DetectedFault(
    val code: FaultCode,
    val scope: DiagScope,
    val severity: FaultSeverity,
    val plainTitle: String,
    val plainDetail: String
)

data class DiagRunResult(
    val scope: DiagScope,
    val passCount: Int,
    val warnCount: Int,
    val failCount: Int,
    val savedFile: File,
    val exportedDownloadFile: File?,
    val durationMs: Long,
    val faults: List<DetectedFault> = emptyList(),
    val verifiedPipes: Map<GpuPipe, String> = emptyMap(),
    val lockedPipeReasons: Map<GpuPipe, String> = emptyMap()
) {
    val bestVerifiedPipe: GpuPipe?
        get() = GpuPipe.orderedByPriority.firstOrNull { it in verifiedPipes }
}

class SystemDiagnosticsRunner(
    private val context: Context,
    private val supervisor: ContainerSupervisor,
    private val prefs: PrefsStore
) {
    private class DiagSink(
        private val fileWriter: PrintWriter,
        private val uiLog: (String) -> Unit
    ) {
        var passes = 0
        var warns = 0
        var fails = 0
        val faults = mutableListOf<DetectedFault>()
        val verifiedPipes = linkedMapOf<GpuPipe, String>()
        val lockedPipeReasons = linkedMapOf<GpuPipe, String>()

        fun section(title: String) {
            emit("")
            emit("[DIAG:SECTION] $title")
        }

        fun detail(msg: String) = emit("[DIAG:INFO] $msg")
        fun verbose(msg: String) { fileWriter.println("[DIAG:DETAIL] $msg") }

        fun pass(msg: String) {
            passes++
            emit("[DIAG:PASS] $msg")
        }

        fun warn(msg: String) {
            warns++
            emit("[DIAG:WARN] $msg")
        }

        fun fail(msg: String) {
            fails++
            emit("[DIAG:FAIL] $msg")
        }

        fun addFault(
            code: FaultCode,
            scope: DiagScope,
            severity: FaultSeverity,
            title: String,
            detail: String
        ) {
            if (faults.none { it.code == code }) {
                faults += DetectedFault(code, scope, severity, title, detail)
            }
        }

        fun fileOnly(msg: String) {
            fileWriter.println(msg)
        }

        fun emit(line: String) {
            fileWriter.println(line)
            uiLog(line)
        }
    }

    private data class ExecOut(
        val exitCode: Int,
        val timedOut: Boolean,
        val lines: List<String>,
        val durationMs: Long
    )

    suspend fun run(
        scope: DiagScope,
        distro: DistroDefinition,
        onLog: (String) -> Unit
    ): DiagRunResult = runScopes(
        scopes = if (scope == DiagScope.FULL_ALL) ALL_SCOPES else listOf(scope),
        labelScope = scope,
        distro = distro,
        exportToDownloads = true,
        onLog = onLog
    )

    suspend fun runScopes(
        scopes: List<DiagScope>,
        labelScope: DiagScope,
        distro: DistroDefinition,
        exportToDownloads: Boolean = false,
        onLog: (String) -> Unit
    ): DiagRunResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val logsDir = EntropicContracts.logsDir(context).apply { mkdirs() }
        val latestFile = File(logsDir, LATEST_DIAG_FILE)
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

        val caps = supervisor.hardwareProbe.probe()
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        // Scope the generated runtime files to THIS distro's node dir (the old shared
        // entropicRuntimeDir clobbered the wrong display.env/ledger), and preserve live
        // state when the hydrant is currently up so a system check never zeroes a running
        // VRAM ledger or wipes glovebox fault quarantines.
        val distroLive = EntropicContracts.isDistroLive(context, distro.id)
        val synth = SynthProcGenerator(context).generateAll(
            config = cfg,
            safeGraphicsOverride = (cfg.gpuPipe == GpuPipe.SOFTWARE),
            activePipe = cfg.latchedPipe ?: cfg.gpuPipe,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver,
            distroId = distro.id,
            preserveLiveState = distroLive
        )
        val rootfsDir = when {
            EntropicContracts.isDistroFilesystemReady(context, distro.id) ->
                EntropicContracts.distroBaseDir(context, distro.id)
            EntropicContracts.distroStagingDir(context, distro.id).isDirectory ->
                EntropicContracts.distroStagingDir(context, distro.id)
            else -> null
        }

        val pw = PrintWriter(FileOutputStream(latestFile, false), true)
        val sink = DiagSink(pw, onLog)
        try {
            sink.section("System Check: ${labelScope.label}")
            sink.detail("Distro : ${distro.displayName} (${distro.mesaAbiKey})")
            sink.detail("Device : ${caps.manufacturer} ${caps.model} • Android ${Build.VERSION.RELEASE} (API ${caps.apiLevel})")
            sink.verbose("Timestamp=$ts | Rootfs=${rootfsDir?.absolutePath ?: "none"} | SessionActive=${EntropicContracts.isSessionLive(context)}")

            // R7-4: the R6-18 staging guard lived one probe deep (probeRootfsAndDe only) —
            // PROOT/UPROOT/GPU/AUDIO/VAAPI/X11/NET would still audit a half-extracted tree
            // (and proposed repairs could wedge the in-progress install). Hoisted here so
            // EVERY scope defers when the rootfs is still being extracted; the per-probe
            // guard in probeRootfsAndDe stays as a second line of defense for any future
            // direct callers.
            if (rootfsDir != null &&
                rootfsDir.absolutePath == EntropicContracts.distroStagingDir(context, distro.id).absolutePath
            ) {
                sink.warn("Distro is still installing (staging rootfs) — diagnostics are deferred until the deployment finishes.")
                sink.emit("[DIAG:SUMMARY] Deferred (deployment in progress) | Passed=0  Warnings=1  Issues=0")
                return@withContext DiagRunResult(
                    scope = labelScope,
                    passCount = 0,
                    warnCount = 1,
                    failCount = 0,
                    savedFile = latestFile,
                    exportedDownloadFile = null,
                    durationMs = System.currentTimeMillis() - t0,
                    faults = emptyList(),
                    verifiedPipes = emptyMap(),
                    lockedPipeReasons = emptyMap()
                )
            }

            for (step in scopes) {
                val st0 = System.currentTimeMillis()
                runCatching {
                    when (step) {
                        DiagScope.HOST_HW -> probeHostHardware(sink, caps, distro)
                        DiagScope.PROOT -> probeProot(sink, distro, cfg, rootfsDir, synth, caps)
                        DiagScope.UPROOT -> probeUproot(sink, cfg, rootfsDir)
                        DiagScope.ROOTFS_DE -> probeRootfsAndDe(sink, distro, cfg, rootfsDir, synth)
                        DiagScope.GPU -> probeGpuAllSix(sink, distro, cfg, caps, rootfsDir, synth)
                        DiagScope.AUDIO -> probeAudioStack(sink, distro, cfg, rootfsDir, synth)
                        DiagScope.VAAPI_VIDEO -> probeVaapiAndCodecs(sink, distro, cfg, caps, rootfsDir, synth)
                        DiagScope.X11_DISPLAY -> probeX11AndDisplay(sink, distro, cfg, rootfsDir, synth)
                        DiagScope.NET_IPC -> probeNetAndIpc(sink, distro, cfg, rootfsDir, synth)
                        DiagScope.FULL_ALL -> Unit
                    }
                }.onFailure { err ->
                    sink.fail("${step.label} check hit an error: ${err.message}")
                    sink.fileOnly(err.stackTraceToString())
                }
                sink.verbose("Step ${step.shortTag} took ${System.currentTimeMillis() - st0}ms")
            }

            val totalMs = System.currentTimeMillis() - t0
            var exportedFile: File? = null
            if (exportToDownloads && Environment.isExternalStorageManager()) {
                runCatching {
                    val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    dlDir.mkdirs()
                    val out = File(dlDir, "entropic-check-${labelScope.shortTag.lowercase(Locale.US)}-$ts.txt")
                    latestFile.copyTo(out, overwrite = true)
                    exportedFile = out
                }
            }

            sink.section("Summary")
            sink.emit("[DIAG:SUMMARY] Passed=${sink.passes}  Warnings=${sink.warns}  Issues=${sink.fails}  (${totalMs}ms)")
            exportedFile?.let { sink.detail("Report saved to Downloads/${it.name}") }

            DiagRunResult(
                scope = labelScope,
                passCount = sink.passes,
                warnCount = sink.warns,
                failCount = sink.fails,
                savedFile = latestFile,
                exportedDownloadFile = exportedFile,
                durationMs = totalMs,
                faults = sink.faults.toList(),
                verifiedPipes = sink.verifiedPipes.toMap(),
                lockedPipeReasons = sink.lockedPipeReasons.toMap()
            )
        } finally {
            runCatching { pw.flush(); pw.close() }
        }
    }

    // ==================== 1. PHONE HARDWARE ====================
    private fun probeHostHardware(sink: DiagSink, caps: DeviceCaps, distro: DistroDefinition) {
        sink.section("1. Phone Hardware & Permissions")
        val socInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}"
        } else Build.HARDWARE
        sink.detail("Chip: $socInfo • Perf cores: ${caps.perfCoreMask} (${caps.perfCoreCount}/${caps.totalCpuCount})")
        sink.verbose("Fingerprint: ${Build.FINGERPRINT}")

        if (!caps.hasArm64) {
            sink.fail("64-bit ARM processor required.")
            sink.addFault(FaultCode.HOST_UNSUPPORTED_ABI, DiagScope.HOST_HW, FaultSeverity.BLOCKER,
                "32-bit phone not supported", "This phone runs 32-bit Android. EntropicLinux requires a 64-bit ARM phone.")
        }
        if (caps.apiLevel < 30) {
            sink.fail("Android 11 or newer required.")
            sink.addFault(FaultCode.HOST_API_TOO_OLD, DiagScope.HOST_HW, FaultSeverity.BLOCKER,
                "Android version too old", "Android 11 (API 30) or newer is required.")
        }

        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
        sink.verbose("Kernel page size: $pageSize bytes")
        if (pageSize >= 16384L) {
            sink.warn("16 KB memory pages detected on this Android kernel.")
            sink.addFault(FaultCode.HOST_16K_PAGES, DiagScope.HOST_HW, FaultSeverity.DEGRADED,
                "16 KB page-size kernel detected", "Enable 16 KB App Compatibility in Developer Options if the Linux engine crashes on launch.")
        }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        sink.detail(String.format(Locale.US, "Memory: %.1f GB total (%.1f GB free) • Storage: %.1f GB free",
            mi.totalMem / GB, mi.availMem / GB, caps.freeStorageGb))

        if (caps.freeStorageBytes < HardwareProbe.MIN_FREE_STORAGE_BYTES) {
            sink.fail(String.format(Locale.US, "Low storage: %.1f GB free (4.5 GB recommended).", caps.freeStorageGb))
            sink.addFault(FaultCode.HOST_LOW_STORAGE, DiagScope.HOST_HW, FaultSeverity.BLOCKER,
                "Not enough free storage", "Less than 4.5 GB is free. Clearing temporary downloads may free enough space.")
        }
        if (caps.ramTier == RamTier.HARD_BLOCK_LOW) {
            sink.warn("Low RAM (<3 GB class): Desktop mode may close unexpectedly.")
            sink.addFault(FaultCode.HOST_LOW_RAM_GUI, DiagScope.HOST_HW, FaultSeverity.DEGRADED,
                "Low memory for full desktop", "Switch to Browser Mode so Android handles the screen without running out of memory.")
        }

        if (caps.canDeploy) {
            sink.pass("Hardware meets requirements (${caps.ramTier.label})")
        }

        val report = PermissionGate(context, prefs).evaluate()
        if (report.allRequiredGranted) {
            sink.pass("All required Android permissions granted")
        } else {
            sink.warn("${report.missingRequiredCount} required permission(s) not finished yet")
            sink.addFault(FaultCode.PERMISSIONS_MISSING, DiagScope.HOST_HW, FaultSeverity.BLOCKER,
                "Required phone permissions missing", "Finish the ${report.missingRequiredCount} remaining item(s) in the Permissions tab.")
        }

        // Save detailed ELF & CPU telemetry to file only
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        nativeDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
            sink.verbose(String.format(Locale.US, "LIB %-20s %.1f KB exec=%s %s", f.name, f.length() / 1024.0, f.canExecute(), inspectElfHeader(f)))
        }
        val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.let { if (it > 0) "${it / 10.0}C" else "N/A" } ?: "N/A"
        sink.verbose("Battery temp: $tempC | Distro ABI: ${distro.mesaAbiKey}")
    }

    // ==================== 2. LINUX ENGINE (PROOT) ====================
    private fun probeProot(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        rootfsDir: File?,
        synth: SynthMountFiles,
        caps: DeviceCaps
    ) {
        sink.section("2. Linux Engine (PRoot)")
        val proot = supervisor.prootBin
        val loader = supervisor.prootLoaderBin
        if (!proot.isFile || !loader.isFile || !proot.canExecute()) {
            sink.fail("Core Linux engine binaries are missing from the app package.")
            sink.addFault(FaultCode.PROOT_MISSING, DiagScope.PROOT, FaultSeverity.BLOCKER,
                "Core Linux engine missing", "Reinstall the full APK containing libproot.so and libproot-loader.so.")
            return
        }
        val ver = runHostCmd(listOf(proot.absolutePath, "--version"), emptyMap(), 2000L)
        dumpExecOut(sink, "proot --version", ver, maxLiveLines = 0)

        if (rootfsDir == null) {
            sink.warn("No Linux system installed yet — skipping live engine test.")
            sink.addFault(FaultCode.LINUX_NOT_DEPLOYED, DiagScope.ROOTFS_DE, FaultSeverity.INFO,
                "No Linux system installed yet", "Open Distros and tap Install to set up your first Linux system.")
            return
        }

        val checkCmd = "set -u; echo ENGINE_ALIVE; uname -r; " +
            "for d in /tmp /dev/shm /var/tmp/entropic-cache /home/entropic /root; do " +
            "  if [ -d \"\$d\" ] && (echo ok > \"\$d/.ent_chk_\$\$\" 2>/dev/null && rm -f \"\$d/.ent_chk_\$\$\"); then " +
            "    echo \"RW:\$d=OK\"; else echo \"RW:\$d=FAIL\"; fi; " +
            "done; " +
            "if [ -d /sdcard ]; then echo SDCARD=OK; else echo SDCARD=MISSING; fi; " +
            "head -n 1 /proc/stat >/dev/null 2>&1 && echo PROC_STAT=OK || echo PROC_STAT=FAIL; " +
            "taskset -c ${caps.perfCoreMask} /bin/sh -c 'echo TASKSET=OK' 2>&1 || echo TASKSET=FAIL"

        val res = runProotCmd(distro.id, rootfsDir, synth, null, false, cfg.prootNoSeccomp, emptyMap(), checkCmd, 5000L)
        dumpExecOut(sink, "proot matrix", res, maxLiveLines = 14)

        if (res.timedOut || res.exitCode != 0 || res.lines.none { it.contains("ENGINE_ALIVE") }) {
            sink.fail("Linux engine test failed (exit=${res.exitCode}).")
            val isSeccomp = res.exitCode == 159 || res.lines.any { it.contains("SIGSYS", true) || it.contains("seccomp", true) }
            if (isSeccomp) {
                sink.addFault(FaultCode.PROOT_SECCOMP_TRAP, DiagScope.PROOT, FaultSeverity.BLOCKER,
                    "Android security filter blocked the Linux engine", "Enabling compatibility seccomp bypass fixes this on most phones.")
            } else {
                sink.addFault(FaultCode.PROOT_EXEC_FAIL, DiagScope.PROOT, FaultSeverity.BLOCKER,
                    "Linux engine failed to run a test command", "Try enabling seccomp compatibility mode or reinstalling the system.")
            }
            return
        }

        if (res.lines.any { it.contains("RW:/dev/shm=FAIL") }) {
            sink.fail("Shared memory folder (/dev/shm) is not writable.")
            sink.addFault(FaultCode.PROOT_SHM_UNWRITABLE, DiagScope.PROOT, FaultSeverity.BLOCKER,
                "Shared memory not writable", "Re-creating the runtime shared memory folder fixes desktop apps.")
        } else {
            sink.pass("Linux engine, shared memory, and CPU core pinning passed (${res.durationMs}ms)")
        }
    }

    // ==================== 3. FAST ENGINE (UPROOT) ====================
    private fun probeUproot(sink: DiagSink, cfg: DistroRuntimeConfig, rootfsDir: File?) {
        sink.section("3. Optional Fast Engine (uProot)")
        val role = supervisor.detectUprootRole()
        when (role) {
            UprootBinaryRole.ABSENT -> {
                sink.detail("Optional fast engine not included — Standard Engine (PRoot) is active.")
            }
            UprootBinaryRole.GPU_DAEMON -> {
                sink.detail("Bundled libuproot.so is a GPU helper (uproot-gpud), not a container engine.")
                if (cfg.runtimeEngine == RuntimeEngine.UPROOT || cfg.uprootVerified) {
                    sink.warn("Profile still had Fast Engine enabled; it should stay on Standard Engine (PRoot).")
                    sink.addFault(FaultCode.UPROOT_IS_GPUD, DiagScope.UPROOT, FaultSeverity.DEGRADED,
                        "Engine setting mismatched", "Switch to the Standard Engine (PRoot) so launches do not fail.")
                } else {
                    sink.pass("Standard Engine (PRoot) is correctly active")
                }
            }
            UprootBinaryRole.CONTAINER_ENGINE -> {
                if (rootfsDir == null) {
                    sink.detail("Fast engine binary present; install a system to test it.")
                    return
                }
                val sharedTmp = EntropicContracts.sharedTmpDir(context)
                val devShm = File(context.filesDir, "runtime_shm").apply { mkdirs() }
                val args = listOf(
                    supervisor.uprootBin.absolutePath,
                    "--rootfs", rootfsDir.absolutePath, "--cwd", "/root",
                    "-b", "/dev", "-b", "${devShm.absolutePath}:/dev/shm",
                    "-b", "/proc", "-b", "/sys", "-b", "${sharedTmp.absolutePath}:/tmp",
                    "--", "/bin/sh", "-c", "echo UPROOT_OK"
                )
                val res = runHostCmd(args, mapOf("TMPDIR" to sharedTmp.absolutePath), 3500L)
                dumpExecOut(sink, "uproot check", res, maxLiveLines = 6)
                if (!res.timedOut && res.exitCode == 0 && res.lines.any { it.contains("UPROOT_OK") }) {
                    sink.pass("Fast Engine (uProot) passed")
                } else {
                    sink.warn("Fast Engine did not pass on this kernel (exit=${res.exitCode}).")
                    if (cfg.runtimeEngine == RuntimeEngine.UPROOT) {
                        sink.addFault(FaultCode.UPROOT_FAILED, DiagScope.UPROOT, FaultSeverity.DEGRADED,
                            "Fast Engine unsupported on this phone", "Switch back to the Standard Engine (PRoot).")
                    }
                }
            }
        }
    }

    // ==================== 4. INSTALLED SYSTEM & DESKTOP ====================
    private fun probeRootfsAndDe(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        rootfsDir: File?,
        synth: SynthMountFiles
    ) {
        sink.section("4. Installed Linux System & Desktop")
        if (rootfsDir == null) {
            sink.warn("No Linux system installed yet.")
            return
        }
        if (rootfsDir.absolutePath == EntropicContracts.distroStagingDir(context, distro.id).absolutePath) {
            // R6-18: this rootfs is a half-extracted staging tree of an in-progress deploy.
            // dpkg --audit on a partial database always reports breakage, and the proposed
            // REPAIR_BROKEN_PACKAGES (dpkg --configure -a) could wedge the very install that
            // is still running. Report benignly and audit after the deployment completes.
            sink.warn("Distro is still installing (staging rootfs) — package and desktop health checks are deferred until the deployment finishes.")
            return
        }
        val pkgAuditSnippet = when (distro.pkgManager.lowercase()) {
            "apt" -> "if command -v dpkg >/dev/null 2>&1; then dpkg --audit 2>&1 || true; fi"
            "apk" -> "if command -v apk >/dev/null 2>&1; then apk fix --simulate >/dev/null 2>&1 || echo 'apk package database needs repair'; fi"
            "xbps" -> "if command -v xbps-pkgdb >/dev/null 2>&1; then xbps-pkgdb -a 2>&1 | grep -iE 'ERROR|broken|unpacked' | head -n 6 || true; fi"
            "pacman" -> "if [ -f /var/lib/pacman/db.lck ]; then echo 'stale /var/lib/pacman/db.lck lockfile'; fi"
            "dnf", "zypper" -> "if command -v rpm >/dev/null 2>&1; then rpm -qa >/dev/null 2>&1 || echo 'rpm database needs rebuild'; fi"
            "portage" -> "if ! command -v emerge >/dev/null 2>&1; then echo 'emerge missing from rootfs'; fi"
            "nix" -> "if ! command -v nix-env >/dev/null 2>&1; then echo 'nix-env missing from rootfs'; fi"
            else -> "if command -v dpkg >/dev/null 2>&1; then dpkg --audit 2>&1 || true; fi"
        }
        val cmd = "echo 'PKG_AUDIT_START'; $pkgAuditSnippet; echo 'PKG_AUDIT_END'; " +
            "for b in startxfce4 startlxqt mate-session cinnamon-session gala cosmic-session labwc wayfire sway xfwm4 eglinfo glxinfo vulkaninfo vainfo aplay ttyd; do " +
            "  command -v \$b >/dev/null 2>&1 && echo \"BIN:\$b=OK\" || echo \"BIN:\$b=MISSING\"; " +
            "done; " +
            "for x in xfwm4 glxinfo eglinfo vulkaninfo vainfo; do " +
            "  xp=\$(command -v \$x 2>/dev/null || true); " +
            "  if [ -n \"\$xp\" ]; then miss=\$(ldd \"\$xp\" 2>/dev/null | grep 'not found' || true); " +
            "    [ -n \"\$miss\" ] && echo \"LDD_MISS:\$x\" || echo \"LDD_OK:\$x\"; fi; " +
            "done"
        val res = runProotCmd(distro.id, rootfsDir, synth, null, false, cfg.prootNoSeccomp, emptyMap(), cmd, 7000L)
        dumpExecOut(sink, "system/desktop audit", res, maxLiveLines = 18)

        val auditStart = res.lines.indexOf("PKG_AUDIT_START")
        val auditEnd = res.lines.indexOf("PKG_AUDIT_END")
        val auditLines = if (auditStart >= 0 && auditEnd > auditStart) {
            res.lines.subList(auditStart + 1, auditEnd).filter { it.isNotBlank() }
        } else emptyList()

        if (auditLines.isNotEmpty()) {
            sink.fail("Incomplete package installation detected (${auditLines.size} item(s)).")
            sink.addFault(FaultCode.LINUX_DPKG_BROKEN, DiagScope.ROOTFS_DE, FaultSeverity.BLOCKER,
                "Interrupted Linux package setup (${distro.pkgManager})", "Running automatic package repair will finish configuring incomplete packages.")
        }
        if (res.lines.any { it.startsWith("LDD_MISS:") }) {
            sink.fail("Missing Linux shared library detected.")
            sink.addFault(FaultCode.LINUX_LDD_MISSING, DiagScope.ROOTFS_DE, FaultSeverity.BLOCKER,
                "Missing Linux system library", "Running package repair will restore missing dependencies.")
        }
        if (cfg.launchMode == LaunchMode.HEADLESS_WEB && res.lines.any { it == "BIN:ttyd=MISSING" }) {
            sink.warn("Browser terminal tool (ttyd) is not installed yet.")
            sink.addFault(FaultCode.LINUX_TTYD_MISSING, DiagScope.ROOTFS_DE, FaultSeverity.DEGRADED,
                "Browser terminal not installed", "Install ttyd so Browser Mode opens right in Chrome.")
        }
        if (auditLines.isEmpty() && res.lines.none { it.startsWith("LDD_MISS:") }) {
            sink.pass("Linux desktop packages and libraries are healthy (${distro.pkgManager})")
        }
    }

    // ==================== 5. GRAPHICS (ALL 6 MODES) ====================
    private fun probeGpuAllSix(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        rootfsDir: File?,
        synth: SynthMountFiles
    ) {
        sink.section("5. Graphics Acceleration (All 6 Modes)")
        sink.detail("GPU access: Adreno=${caps.kgslRw} • Mali=${caps.maliRw} • Vulkan 1.1+=${caps.hasVulkan11}")
        sink.verbose("kgsl=${nodeAccessSummary(File("/dev/kgsl-3d0"))} | mali=${nodeAccessSummary(File("/dev/mali0"))}")

        val kgslReady = supervisor.vaultManager.isVaultReady(distro.mesaAbiKey, "kgsl")
        val panvkReady = supervisor.vaultManager.isVaultReady(distro.mesaAbiKey, "panvk")

        if (!distro.gpuVaultSupported) {
            // A6: on vault-less tiers the missing pack is the expected, supported configuration —
            // report it as informational, never as a "download the driver pack" action.
            sink.pass("${distro.displayName} runs on the software/ThinGUI tier by design" +
                distro.gpuVaultNote.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty() + ".")
        } else {
            if (caps.kgslRw && !kgslReady) {
                sink.warn("Adreno graphics driver pack is not downloaded yet.")
                sink.addFault(FaultCode.GPU_KGSL_VAULT_MISSING, DiagScope.GPU, FaultSeverity.DEGRADED,
                    "Adreno graphics driver pack missing", "Download the isolated Adreno driver pack to unlock full hardware graphics.")
            }
            if (caps.maliRw && !panvkReady) {
                sink.warn("Mali graphics driver pack is not downloaded yet.")
                sink.addFault(FaultCode.GPU_PANVK_VAULT_MISSING, DiagScope.GPU, FaultSeverity.DEGRADED,
                    "Mali graphics driver pack missing", "Download the isolated Mali driver pack to test hardware graphics.")
            }
        }
        if (!caps.hasVirglServer) {
            sink.verbose("libvirglserver.so not bundled (Universal Vulkan/3D bridge unavailable).")
            if (!caps.kgslRw && !caps.maliRw) {
                sink.addFault(FaultCode.GPU_VIRGL_NOT_BUNDLED, DiagScope.GPU, FaultSeverity.INFO,
                    "Universal 3D bridge not included", "This build uses Compatibility 2D Mode with hardware video playback on non-Adreno chips.")
            }
        }

        if (rootfsDir == null) {
            sink.warn("Install a Linux system to test live graphics drivers.")
            return
        }

        val gates = supervisor.hardwareProbe.evaluateGpuGates(caps, distro.mesaAbiKey, supervisor.vaultManager).associateBy { it.pipe }

        for (pipe in GpuPipe.orderedByPriority) {
            val gate = gates[pipe]
            if (gate == null || !gate.unlocked) {
                val reason = gate?.blockerReason ?: "Not available"
                sink.lockedPipeReasons[pipe] = reason
                sink.detail("R${pipe.priorityRung} ${pipe.displayLabel}: Unavailable ($reason)")
                continue
            }

            val env = supervisor.ladderResolver.buildPipeEnv(pipe, distro.mesaAbiKey, cfg, caps, safeModeOverride = false)
            val vaultDir = pipe.vaultId?.let { supervisor.vaultManager.vaultDir(distro.mesaAbiKey, it) }
            val bindMali = (pipe == GpuPipe.PANVK_ZINK)
            sink.verbose("Testing R${pipe.priorityRung} (${pipe.technicalName}) env=${env}")

            var startedVirgl = false
            if (pipe.requiresVirglDaemon) {
                // Probe owns the daemon only when IT spawned it. The old !sessionRunning
                // heuristic leaked: a live session that doesn't use virgl left our probe
                // daemon running until the next stop. Ownership follows who started it.
                val alreadyRunning = supervisor.ladderResolver.isVirglDaemonAlive()
                val ok = supervisor.ladderResolver.ensureVirglDaemonReady(pipe == GpuPipe.VENUS_ZINK, 1500L) { sink.verbose(it) }
                if (!ok) {
                    sink.lockedPipeReasons[pipe] = "Host 3D bridge failed to start"
                    sink.warn("R${pipe.priorityRung} ${pipe.displayLabel}: host bridge failed")
                    continue
                }
                startedVirgl = !alreadyRunning
            }

            try {
                var vkOk = true
                var vkDeviceName = ""
                if (pipe == GpuPipe.TURNIP_ZINK || pipe == GpuPipe.PANVK_ZINK || pipe == GpuPipe.VENUS_ZINK) {
                    val vkRes = runProotCmd(distro.id, rootfsDir, synth, vaultDir, bindMali, cfg.prootNoSeccomp, env,
                        "VK_LOADER_DEBUG=error vulkaninfo --summary 2>&1", 4000L)
                    dumpExecOut(sink, "R${pipe.priorityRung} vulkaninfo", vkRes, maxLiveLines = 0)
                    vkOk = !vkRes.timedOut && vkRes.exitCode == 0 && vkRes.lines.any {
                        val l = it.lowercase()
                        l.contains("turnip") || l.contains("adreno") || l.contains("mali") || l.contains("panvk") || l.contains("venus")
                    }
                    vkDeviceName = vkRes.lines.firstOrNull { it.contains("deviceName", true) }
                        ?.substringAfter("=")?.trim().orEmpty()
                }

                val glCmd = "EGL_LOG_LEVEL=warning eglinfo -p surfaceless -B 2>&1; RC=\$?; echo [EGL_RC=\$RC]"
                val glRes = runProotCmd(distro.id, rootfsDir, synth, vaultDir, bindMali, cfg.prootNoSeccomp, env, glCmd, 4000L)
                dumpExecOut(sink, "R${pipe.priorityRung} eglinfo", glRes, maxLiveLines = 0)

                val glOk = !glRes.timedOut && glRes.lines.any { it.contains("[EGL_RC=0]") }
                val renderer = glRes.lines.firstOrNull { it.lowercase().contains("renderer:") }
                    ?.substringAfter(":")?.trim().orEmpty()
                val lowerGl = glRes.lines.joinToString(" ").lowercase()

                when (pipe) {
                    GpuPipe.TURNIP_ZINK -> {
                        val isZink = glOk && lowerGl.contains("zink") && !lowerGl.contains("llvmpipe")
                        if (vkOk && isZink) {
                            val label = listOf(vkDeviceName, renderer).filter { it.isNotBlank() }.joinToString(" / ").ifBlank { "Turnip + Zink" }
                            sink.verifiedPipes[pipe] = label
                            sink.pass("R1 ${pipe.displayLabel}: Ready ($label)")
                        } else if (vkOk && glOk && !lowerGl.contains("zink")) {
                            sink.warn("R1 ${pipe.displayLabel}: Vulkan works ($vkDeviceName), but OpenGL was routed to $renderer instead of Zink.")
                            sink.addFault(FaultCode.GPU_R2_ZINK_HIJACKED, DiagScope.GPU, FaultSeverity.DEGRADED,
                                "Vulkan OpenGL bridge bypassed", "Updating the Zink loader override fixes this.")
                        } else {
                            sink.warn("R1 ${pipe.displayLabel}: Failed check")
                            sink.addFault(FaultCode.GPU_TURNIP_FAILED, DiagScope.GPU, FaultSeverity.DEGRADED,
                                "Adreno Vulkan Graphics did not start", "Will try Adreno Direct GL next.")
                        }
                    }
                    GpuPipe.FREEDRENO -> {
                        val realHw = glOk && !lowerGl.contains("llvmpipe") && (lowerGl.contains("freedreno") || lowerGl.contains("fd7") || lowerGl.contains("fd6") || lowerGl.contains("adreno"))
                        if (realHw) {
                            val label = renderer.ifBlank { "Adreno GL" }
                            sink.verifiedPipes[pipe] = label
                            sink.pass("R2 ${pipe.displayLabel}: Ready ($label)")
                        } else {
                            sink.warn("R2 ${pipe.displayLabel}: Failed check")
                            sink.addFault(FaultCode.GPU_FREEDRENO_FAILED, DiagScope.GPU, FaultSeverity.DEGRADED,
                                "Adreno Direct GL did not start", "Other graphics modes can still be used.")
                        }
                    }
                    GpuPipe.PANVK_ZINK -> {
                        if (vkOk && glOk && lowerGl.contains("zink")) {
                            sink.verifiedPipes[pipe] = renderer.ifBlank { "Mali PanVK + Zink" }
                            sink.pass("R3 ${pipe.displayLabel}: Ready")
                        } else {
                            sink.warn("R3 ${pipe.displayLabel}: Failed on this kernel")
                            sink.addFault(FaultCode.GPU_R3_FAILED, DiagScope.GPU, FaultSeverity.DEGRADED,
                                "Mali Vulkan unsupported on this kernel", "Stepping down to the next available graphics mode.")
                        }
                    }
                    GpuPipe.VENUS_ZINK -> {
                        // Venus presents OpenGL through Zink exactly like Turnip/PanVK — require a real
                        // Zink renderer so a silent llvmpipe fallback is never latched as hardware-verified.
                        if (vkOk && glOk && lowerGl.contains("zink")) {
                            sink.verifiedPipes[pipe] = renderer.ifBlank { "Venus Vulkan" }
                            sink.pass("R4 ${pipe.displayLabel}: Ready")
                        } else {
                            sink.warn("R4 ${pipe.displayLabel}: Failed check")
                        }
                    }
                    GpuPipe.VIRGL -> {
                        if (glOk && lowerGl.contains("virgl")) {
                            sink.verifiedPipes[pipe] = renderer.ifBlank { "VirGL" }
                            sink.pass("R5 ${pipe.displayLabel}: Ready")
                        } else {
                            sink.warn("R5 ${pipe.displayLabel}: Failed check")
                        }
                    }
                    GpuPipe.SOFTWARE -> {
                        if (glOk) {
                            sink.verifiedPipes[pipe] = renderer.ifBlank { "llvmpipe 2D" }
                            sink.pass("R6 ${pipe.displayLabel}: Ready (${renderer.ifBlank { "2D CPU" }})")
                        }
                    }
                }
            } finally {
                if (startedVirgl) supervisor.ladderResolver.stopVirglDaemon()
            }
        }

        val hasAnyHwPipe = sink.verifiedPipes.keys.any { it != GpuPipe.SOFTWARE }
        if (!hasAnyHwPipe) {
            sink.addFault(FaultCode.GPU_SOFTWARE_ONLY, DiagScope.GPU, FaultSeverity.INFO,
                "Running in Compatibility 2D Mode", "3D hardware acceleration is not available on this phone, so 2D desktop mode and hardware video playback will be used.")
        }
    }

    // ==================== 6. SOUND ====================
    private fun probeAudioStack(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        rootfsDir: File?,
        synth: SynthMountFiles
    ) {
        sink.section("6. Sound")
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val rate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) ?: "48000"
        val outCount = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.size ?: 0
        sink.detail("Android audio: ${rate} Hz • $outCount output device(s)")

        val mkfifoCmd = AudioBridgeServer.probeMkfifoCommand()
        val testFifo = File(EntropicContracts.entropicRuntimeDir(context), ".audio_diag_test.fifo")
        val fifoOk = AudioBridgeServer.ensureFifo(testFifo) { sink.verbose(it) }
        if (testFifo.exists()) testFifo.delete()

        if (mkfifoCmd != null && fifoOk) {
            sink.pass("Audio pipe creation verified (${mkfifoCmd.joinToString(" ")})")
        } else {
            sink.fail("Could not create Android audio pipe (mkfifo unavailable).")
            sink.addFault(FaultCode.AUDIO_MKFIFO_UNAVAILABLE, DiagScope.AUDIO, FaultSeverity.DEGRADED,
                "Audio pipe helper unavailable", "Linux apps will still run, but sound output may be muted.")
        }

        if (rootfsDir != null) {
            val asound = File(rootfsDir, "etc/asound.conf")
            if (asound.isFile) {
                sink.pass("Linux audio routing (/etc/asound.conf) is configured")
            } else {
                sink.warn("Linux audio config (/etc/asound.conf) is missing.")
                sink.addFault(FaultCode.AUDIO_ASOUND_MISSING, DiagScope.AUDIO, FaultSeverity.DEGRADED,
                    "Linux sound configuration missing", "Auto-Fix can restore /etc/asound.conf instantly.")
            }
            val res = runProotCmd(distro.id, rootfsDir, synth, null, false, cfg.prootNoSeccomp, emptyMap(), "aplay -L 2>&1 | head -n 8", 2500L)
            dumpExecOut(sink, "aplay -L", res, maxLiveLines = 0)
        }
    }

    // ==================== 7. VIDEO HARDWARE ====================
    private fun probeVaapiAndCodecs(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        rootfsDir: File?,
        synth: SynthMountFiles
    ) {
        sink.section("7. Video Hardware")
        val mimes = listOf("video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01")
        var dec = 0
        var enc = 0
        runCatching {
            for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!info.isHardwareAccelerated) continue
                val hit = info.supportedTypes.any { t -> mimes.any { t.equals(it, true) } }
                if (!hit) continue
                if (info.isEncoder) enc++ else dec++
                sink.verbose("Codec ${if (info.isEncoder) "ENC" else "DEC"}: ${info.name}")
            }
        }
        if (dec > 0) {
            sink.pass("Hardware video acceleration ready ($dec decoders, $enc encoders)")
        } else {
            sink.warn("No hardware video decoders reported by Android.")
            sink.addFault(FaultCode.VAAPI_NO_HW_CODECS, DiagScope.VAAPI_VIDEO, FaultSeverity.INFO,
                "No hardware video decoders found", "Video playback will use CPU decoding.")
        }

        if (rootfsDir != null && cfg.vaapiEnabled) {
            val hasVaDrv = File(supervisor.vaultManager.vaultDir(distro.mesaAbiKey, "kgsl"),
                "usr/lib/aarch64-linux-gnu/dri/termuxva_drv_video.so").exists() ||
                File(rootfsDir, "usr/lib/aarch64-linux-gnu/dri/termuxva_drv_video.so").exists()
            if (hasVaDrv) {
                sink.pass("Linux hardware video bridge driver (termuxva) present")
            } else if (!distro.gpuVaultSupported) {
                sink.verbose("Hardware video bridge driver unavailable on this vault-less tier (expected).")
            } else {
                sink.warn("Linux hardware video bridge driver not present yet.")
                sink.addFault(FaultCode.VAAPI_DRIVER_MISSING, DiagScope.VAAPI_VIDEO, FaultSeverity.INFO,
                    "Video bridge driver not installed", "Pull the graphics driver pack or disable hardware video bridge.")
            }
        }
    }

    // ==================== 8. DISPLAY BRIDGE ====================
    private fun probeX11AndDisplay(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        rootfsDir: File?,
        synth: SynthMountFiles
    ) {
        sink.section("8. Display Bridge")
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val mode = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode
        val metrics = context.resources.displayMetrics
        sink.detail("Screen: ${metrics.widthPixels}x${metrics.heightPixels} @ ${mode?.refreshRate?.toInt() ?: 60}Hz • Target: ${cfg.displayWidth}x${cfg.displayHeight}")

        val stack = EntropicDisplayBridge.describeDisplayStack(context, rootfsDir, distro.id)
        if (stack.ready) {
            sink.pass(stack.summary)
        } else {
            sink.warn(stack.summary)
        }
        stack.details.forEach { sink.detail(it) }
        val nodeRt = EntropicContracts.nodeRuntimeDir(context, distro.id)
        val rtDir = if (nodeRt.listFiles()?.isNotEmpty() == true) nodeRt else EntropicContracts.entropicRuntimeDir(context)
        listOf("hwc-trace.log" to 20, "presentd.log" to 20, "xvfb.log" to 15, "desktop.log" to 20, "panel-rescue.log" to 15).forEach { (fname, limit) ->
            val f = File(rtDir, fname)
            if (f.isFile && f.length() > 0L) {
                sink.verbose("[$fname] (${f.length()}B):")
                runCatching { f.readLines().takeLast(limit).forEach { sink.verbose("  $it") } }
            }
        }
        val isWaylandHydrant = File(nodeRt, "wayland-0").exists()
        if (rootfsDir != null && EntropicContracts.isDistroLive(context, distro.id) && !isWaylandHydrant) {
            val res = runProotCmd(distro.id, rootfsDir, synth, null, false, cfg.prootNoSeccomp, emptyMap(),
                "DISPLAY=:${EntropicContracts.displaySlotFor(context, distro.id)} xrandr 2>&1 | head -n 8", 2500L) /* R14 (audit M-35/KD-1): the real persisted slot, not the label-hash — non-catalog distros booted on displaySlotFor's slot but were probed on the hash */
            dumpExecOut(sink, "xrandr", res, maxLiveLines = 4)
        }
    }

    // ==================== 9. INTERNET & DNS ====================
    private fun probeNetAndIpc(
        sink: DiagSink,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        rootfsDir: File?,
        synth: SynthMountFiles
    ) {
        sink.section("9. Internet, DNS & Stability")
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        if (net == null) {
            sink.warn("Phone appears to be offline.")
            sink.addFault(FaultCode.NET_OFFLINE, DiagScope.NET_IPC, FaultSeverity.DEGRADED,
                "No internet connection", "Connect to Wi-Fi or mobile data to download systems or updates.")
        } else {
            val nc = cm.getNetworkCapabilities(net)
            val lp = cm.getLinkProperties(net)
            val kind = buildList {
                if (nc?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("Wi-Fi")
                if (nc?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("Mobile")
                if (nc?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            }.joinToString(" + ").ifBlank { "Connected" }
            sink.pass("Network connected ($kind)")
            sink.verbose("DNS servers: ${lp?.dnsServers?.joinToString { it.hostAddress.orEmpty() }}")
        }

        val sigkills = prefs.recentSigkillCount(distro.id, 60_000L)
        if (sigkills >= 2) {
            sink.fail("Android stopped the desktop $sigkills times in 60s (process limit).")
            sink.addFault(FaultCode.OS_PHANTOM_KILL_REPEAT, DiagScope.NET_IPC, FaultSeverity.BLOCKER,
                "Android is closing the Linux desktop", "Turn on 'Disable child process restrictions' in Developer Options and set Battery to Unrestricted.")
        }

        if (rootfsDir != null && net != null) {
            val cmd = "cat /etc/resolv.conf | grep nameserver | head -n 3; " +
                "getent hosts deb.devuan.org >/dev/null 2>&1 && echo DNS_OK || echo DNS_FAIL"
            val res = runProotCmd(distro.id, rootfsDir, synth, null, false, cfg.prootNoSeccomp, emptyMap(), cmd, 4500L)
            dumpExecOut(sink, "guest DNS", res, maxLiveLines = 4)
            if (res.lines.any { it.contains("DNS_OK") }) {
                sink.pass("Linux internet DNS resolution works")
            } else {
                sink.fail("Linux could not resolve web addresses.")
                sink.addFault(FaultCode.NET_DNS_FAILED, DiagScope.NET_IPC, FaultSeverity.DEGRADED,
                    "Linux internet lookup failed", "Syncing Android's active DNS servers into Linux fixes this.")
            }
        }
    }

    // ==================== HELPERS ====================
    private fun runProotCmd(
        distroId: String,
        rootfsDir: File,
        synth: SynthMountFiles,
        vaultDir: File?,
        bindMali: Boolean,
        prootNoSeccomp: Boolean,
        extraEnv: Map<String, String>,
        shellCmd: String,
        timeoutMs: Long
    ): ExecOut {
        val proot = supervisor.prootBin
        val loader = supervisor.prootLoaderBin
        if (!proot.isFile || !loader.isFile) return ExecOut(-1, false, listOf("PRoot missing"), 0L)
        val sharedTmp = EntropicContracts.sharedTmpDir(context)
        val prootTmp = File(sharedTmp, "proot-tmp").apply { mkdirs() }
        val scratchDir = EntropicContracts.scratchDir(context, distroId).apply { mkdirs() }
        // Live hydrants keep their X11 socket + SHM under per-node dirs; probes must see the same view.
        val hydrantLive = EntropicContracts.isDistroLive(context, distroId)
        val guestTmp = if (hydrantLive) EntropicContracts.nodeTmpDir(context, distroId).apply { mkdirs() } else sharedTmp
        val devShm = (if (hydrantLive) EntropicContracts.nodeShmDir(context, distroId) else File(context.filesDir, "runtime_shm")).apply { mkdirs() }
        File(sharedTmp, "entropic/runtime").mkdirs()
        File(rootfsDir, "dev/shm").mkdirs()
        File(rootfsDir, "opt/entropic/gpu").mkdirs()
        File(rootfsDir, "var/tmp/entropic-cache").mkdirs()

        val args = mutableListOf(
            proot.absolutePath, "--kill-on-exit", "--link2symlink", "-0",
            "-r", rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "${devShm.absolutePath}:/dev/shm",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${synth.procStat.absolutePath}:/proc/stat",
            "-b", "${synth.procLoadAvg.absolutePath}:/proc/loadavg",
            "-b", "${synth.procUptime.absolutePath}:/proc/uptime",
            "-b", "${synth.procMemInfo.absolutePath}:/proc/meminfo",
            "-b", "${synth.resolvConf.absolutePath}:/etc/resolv.conf",
            "-b", "${guestTmp.absolutePath}:/tmp",
            "-b", "${scratchDir.absolutePath}:/var/tmp/entropic-cache"
        )
        if (File("/sdcard").exists()) args += listOf("-b", "/sdcard:/sdcard")
        if (File("/dev/kgsl-3d0").exists()) args += listOf("-b", "/dev/kgsl-3d0")
        if (bindMali && File("/dev/mali0").exists()) args += listOf("-b", "/dev/mali0")
        if (vaultDir != null && vaultDir.isDirectory) {
            args += listOf("-b", "${vaultDir.absolutePath}:${GpuVaultManager.GUEST_MOUNT_PATH}")
        }
        args += listOf(
            "-w", "/root",
            "/usr/bin/env", "-i",
            "HOME=/root", "LANG=C.UTF-8",
            "XDG_RUNTIME_DIR=/tmp/entropic/runtime",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        )
        extraEnv.forEach { (k, v) -> args += "$k=$v" }
        args += listOf("/bin/sh", "-c", shellCmd)

        val hostEnv = linkedMapOf(
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_TMP_DIR" to prootTmp.absolutePath,
            "TMPDIR" to sharedTmp.absolutePath
        )
        if (prootNoSeccomp) hostEnv["PROOT_NO_SECCOMP"] = "1"
        return runHostCmd(args, hostEnv, timeoutMs)
    }

    private fun runHostCmd(cmd: List<String>, envMap: Map<String, String>, timeoutMs: Long): ExecOut {
        val t0 = System.currentTimeMillis()
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        val env = pb.environment()
        env.clear()
        envMap.forEach { (k, v) -> env[k] = v }
        val proc = runCatching { pb.start() }.getOrElse { err ->
            return ExecOut(-1, false, listOf("Spawn error: ${err.message}"), System.currentTimeMillis() - t0)
        }
        val lines = mutableListOf<String>()
        val reader = Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { seq ->
                    seq.forEach { line ->
                        synchronized(lines) { if (lines.size < 2000) lines += line }
                    }
                }
            }
        }, "entropic-diag-reader").apply { isDaemon = true; start() }

        val done = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) runCatching { HostProcessTree.killTreeForcibly(proc) }
        // The process has exited (or was killed): EOF is delivered to the pipe, so the
        // reader thread finishes promptly. Join it with a generous bound — a 300ms join
        // could time out mid-flush and silently drop the final output lines, flipping
        // verdicts like DNS_OK / RW:/dev/shm=OK to false negatives.
        runCatching { reader.join(2_000L) }
        val snapshot = synchronized(lines) { lines.toList() }
        val code = if (done) proc.exitValue() else -9
        return ExecOut(code, !done, snapshot, System.currentTimeMillis() - t0)
    }

    private fun dumpExecOut(sink: DiagSink, label: String, out: ExecOut, maxLiveLines: Int) {
        sink.fileOnly("[$label] exit=${out.exitCode} timeout=${out.timedOut} dt=${out.durationMs}ms lines=${out.lines.size}")
        out.lines.forEach { sink.fileOnly("    | $it") }
        if (maxLiveLines <= 0) return
        val nonEmpty = out.lines.map { it.trimEnd() }.filter { it.isNotBlank() }
        nonEmpty.take(maxLiveLines).forEach { sink.detail("  ${it.take(180)}") }
        if (nonEmpty.size > maxLiveLines) {
            sink.detail("  ... (${nonEmpty.size - maxLiveLines} more lines saved to full report)")
        }
    }

    private fun nodeAccessSummary(f: File): String {
        val r = runCatching { Os.access(f.absolutePath, OsConstants.R_OK) }.getOrDefault(false)
        val w = runCatching { Os.access(f.absolutePath, OsConstants.W_OK) }.getOrDefault(false)
        val exists = f.exists() || r || w
        if (!exists) return "absent"
        val lstatOk = runCatching { Os.lstat(f.absolutePath) != null }.getOrDefault(false)
        return if (lstatOk) "present r=$r w=$w" else "present (SELinux stat-hidden) r=$r w=$w"
    }

    private fun inspectElfHeader(f: File): String = runCatching {
        if (!f.isFile || f.length() < 20L) return@runCatching "not-elf"
        RandomAccessFile(f, "r").use { raf ->
            val hdr = ByteArray(20)
            raf.readFully(hdr)
            if (hdr[0] != 0x7F.toByte() || hdr[1] != 'E'.code.toByte() || hdr[2] != 'L'.code.toByte() || hdr[3] != 'F'.code.toByte()) {
                return@runCatching "non-ELF"
            }
            val cls = if (hdr[4].toInt() == 2) "ELF64" else "ELF32"
            val eMach = (hdr[18].toInt() and 0xFF) or ((hdr[19].toInt() and 0xFF) shl 8)
            val machStr = if (eMach == 0xB7) "AArch64" else "0x${eMach.toString(16)}"
            "$cls $machStr"
        }
    }.getOrDefault("err")

    companion object {
        const val LATEST_DIAG_FILE = "entropic-diag-latest.txt"
        val ALL_SCOPES = listOf(
            DiagScope.HOST_HW,
            DiagScope.PROOT,
            DiagScope.UPROOT,
            DiagScope.ROOTFS_DE,
            DiagScope.GPU,
            DiagScope.AUDIO,
            DiagScope.VAAPI_VIDEO,
            DiagScope.X11_DISPLAY,
            DiagScope.NET_IPC
        )
        private const val GB = 1024.0 * 1024.0 * 1024.0
    }
}
