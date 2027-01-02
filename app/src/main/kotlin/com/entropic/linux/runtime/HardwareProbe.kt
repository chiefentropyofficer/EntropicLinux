package com.entropic.linux.runtime

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.Display
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.LaunchMode
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class OemProfile(val label: String) {
    SAMSUNG("Samsung One UI"),
    HONOR_HUAWEI("Honor / Huawei"),
    XIAOMI_POCO("Xiaomi / Poco"),
    GENERIC("Android")
}

enum class RamTier(val label: String) {
    HARD_BLOCK_LOW("Low memory (Browser Mode)"),
    CONSTRAINED_LXQT("Compact (Light Desktop)"),
    STANDARD_DESKTOP("Standard Desktop"),
    HEADROOM_PRO("High Memory (Full Speed)")
}

data class NativeDisplayProfile(
    val physicalWidth: Int,
    val physicalHeight: Int,
    val safeWidth: Int,
    val safeHeight: Int,
    val recommendedDpi: Int,
    val refreshHz: Int
)

data class GpuPipeGate(
    val pipe: GpuPipe,
    val unlocked: Boolean,
    val blockerReason: String?
)

data class DeviceCaps(
    val manufacturer: String,
    val model: String,
    val apiLevel: Int,
    val oemProfile: OemProfile,
    val hasArm64: Boolean,
    val totalRamBytes: Long,
    val availRamBytes: Long,
    val freeStorageBytes: Long,
    val ramTier: RamTier,
    val totalCpuCount: Int,
    val perfCoreMask: String,
    val perfCoreCount: Int,
    val kgslExists: Boolean,
    val kgslRw: Boolean,
    val maliExists: Boolean,
    val maliRw: Boolean,
    val hasVulkan11: Boolean,
    val vulkanVersionHex: String,
    val glesVersionMajor: Int,
    val hasGles30: Boolean,
    val hasVirglServer: Boolean,
    val hasXlorie: Boolean,
    val hasProotStack: Boolean,
    val hasUproot: Boolean,
    val hasBsdtar: Boolean,
    val hasBusybox: Boolean,
    val hardBlockReason: String?,
    val guiBlockReason: String?,
    val nativeRefreshHz: Int = 60,
    val hasHwcEngine: Boolean = false,
    val socGpuDetail: String = ""
) {
    val canDeploy: Boolean get() = hardBlockReason == null
    val canRunGui: Boolean get() = hardBlockReason == null && guiBlockReason == null

    val recommendedDefaultDe: DesktopFlavor
        get() = when (ramTier) {
            RamTier.HARD_BLOCK_LOW, RamTier.CONSTRAINED_LXQT -> DesktopFlavor.LXQT
            RamTier.STANDARD_DESKTOP, RamTier.HEADROOM_PRO -> DesktopFlavor.XFCE
        }

    val recommendedLaunchMode: LaunchMode
        get() = if (canRunGui) LaunchMode.DESKTOP else LaunchMode.HEADLESS_WEB

    val totalRamGb: Double get() = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
    val availRamGb: Double get() = availRamBytes / (1024.0 * 1024.0 * 1024.0)
    val freeStorageGb: Double get() = freeStorageBytes / (1024.0 * 1024.0 * 1024.0)
}

class HardwareProbe(private val context: Context) {

    fun probe(): DeviceCaps {
        val mfg = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val api = Build.VERSION.SDK_INT
        val hasArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRam = memInfo.totalMem
        val availRam = memInfo.availMem

        val freeStorage = runCatching {
            StatFs(context.filesDir.absolutePath).availableBytes
        }.getOrDefault(0L)

        val ramTier = when {
            totalRam < MIN_GUI_USABLE_RAM_BYTES -> RamTier.HARD_BLOCK_LOW
            totalRam < CONSTRAINED_RAM_CEILING_BYTES -> RamTier.CONSTRAINED_LXQT
            totalRam < PRO_RAM_FLOOR_BYTES -> RamTier.STANDARD_DESKTOP
            else -> RamTier.HEADROOM_PRO
        }

        val cpuCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val (perfMask, perfCount) = detectPerfCoreCluster(cpuCount)
        val nativeHz = queryNativeRefreshHz()

        val kgslFile = File("/dev/kgsl-3d0")
        var kgslRw = isNodeReadWritable(kgslFile)
        var kgslExists = kgslRw || kgslFile.exists()

        val maliFile = File("/dev/mali0")
        var maliRw = isNodeReadWritable(maliFile)
        var maliExists = maliRw || maliFile.exists()

        val vulkanVer = queryVulkanFeatureVersion()
        val hasVulkan11 = vulkanVer >= VULKAN_1_1_VERSION
        val glesRaw = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        val glesMajor = (glesRaw shr 16) and 0xFFFF
        val hasGles30 = glesRaw >= 0x00030000

        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val hasProot = File(nativeDir, "libproot.so").let { it.isFile && it.canExecute() }
        val hasProotLoader = File(nativeDir, "libproot-loader.so").let { it.isFile && it.canExecute() }
        val uprootFile = File(nativeDir, "libuproot.so")
        val hasUproot = uprootFile.isFile && uprootFile.canExecute()
        val hasBsdtar = File(nativeDir, "libbsdtar.so").let { it.isFile && it.canExecute() }
        val hasBusybox = File(nativeDir, "libbusybox.so").let { it.isFile && it.canExecute() }
        val hasHwcEngine = File(nativeDir, "libentropic_hwc.so").isFile
        val hasXlorie = hasHwcEngine
        val hasVirglServer = File(nativeDir, "libvirglserver.so").let { it.isFile && it.canExecute() }

        var socDetail = ""
        if (hasUproot && (kgslExists || maliExists)) {
            val socJson = probeSocViaGpud(uprootFile)
            if (socJson != null) {
                val adrenoCore = socJson.optString("adreno_core", "").trim()
                val chipId = socJson.optString("chip_id", "").trim()
                val kbaseVer = socJson.optString("kbase_version", "").trim()
                if (socJson.has("turnip_hw_ok") && !socJson.optBoolean("turnip_hw_ok", true) && kgslRw) {
                    // Preserve node presence while recording ioctl allocation gate if blocked by OEM SELinux
                    socDetail = "KGSL ioctl restricted (${adrenoCore.ifBlank { chipId }})"
                } else if (adrenoCore.isNotBlank() || chipId.isNotBlank()) {
                    kgslExists = true
                    socDetail = listOf(adrenoCore, chipId).filter { it.isNotBlank() }.joinToString(" ")
                } else if (kbaseVer.isNotBlank()) {
                    maliExists = true
                    socDetail = "Mali kbase $kbaseVer"
                }
            }
        }

        val hardBlock = when {
            !hasArm64 -> "64-bit ARM phone required."
            api < 30 -> "Android 11 or newer required."
            freeStorage < MIN_FREE_STORAGE_BYTES ->
                String.format(Locale.US, "Only %.1f GB free. At least 4.5 GB is needed.", freeStorage / (1024.0 * 1024.0 * 1024.0))
            else -> null
        }

        val guiBlock = when {
            ramTier == RamTier.HARD_BLOCK_LOW -> "Not enough memory for Full Desktop. Browser Mode will be used."
            !hasHwcEngine -> "Native HWC display library (libentropic_hwc.so) missing from app package."
            else -> null
        }

        return DeviceCaps(
            manufacturer = mfg,
            model = model,
            apiLevel = api,
            oemProfile = detectOemProfile(mfg, Build.BRAND.orEmpty()),
            hasArm64 = hasArm64,
            totalRamBytes = totalRam,
            availRamBytes = availRam,
            freeStorageBytes = freeStorage,
            ramTier = ramTier,
            totalCpuCount = cpuCount,
            perfCoreMask = perfMask,
            perfCoreCount = perfCount,
            kgslExists = kgslExists,
            kgslRw = kgslRw,
            maliExists = maliExists,
            maliRw = maliRw,
            hasVulkan11 = hasVulkan11,
            vulkanVersionHex = "0x${vulkanVer.toString(16)}",
            glesVersionMajor = glesMajor,
            hasGles30 = hasGles30,
            hasVirglServer = hasVirglServer,
            hasXlorie = hasXlorie,
            hasProotStack = hasProot && hasProotLoader,
            hasUproot = hasUproot,
            hasBsdtar = hasBsdtar,
            hasBusybox = hasBusybox,
            hardBlockReason = hardBlock,
            guiBlockReason = guiBlock,
            nativeRefreshHz = nativeHz,
            hasHwcEngine = hasHwcEngine,
            socGpuDetail = socDetail
        )
    }

    fun evaluateGpuGates(
        caps: DeviceCaps,
        abiKey: String,
        vaultManager: GpuVaultManager,
        vaultSupported: Boolean = true
    ): List<GpuPipeGate> {
        val hasKgslVault = vaultManager.isVaultReady(abiKey, "kgsl")
        val hasPanvkVault = vaultManager.isVaultReady(abiKey, "panvk")

        return GpuPipe.orderedByPriority.map { pipe ->
            when (pipe) {
                GpuPipe.TURNIP_ZINK, GpuPipe.FREEDRENO -> when {
                    !caps.kgslExists -> GpuPipeGate(pipe, false, "Requires Snapdragon Adreno chip")
                    !caps.kgslRw -> GpuPipeGate(pipe, false, "Adreno GPU access blocked by Android")
                    !vaultSupported -> GpuPipeGate(pipe, false, "GPU vaults are not supported on this distro tier")
                    !hasKgslVault -> GpuPipeGate(pipe, false, "Adreno driver pack not downloaded yet")
                    else -> GpuPipeGate(pipe, true, null)
                }
                GpuPipe.PANVK_ZINK -> when {
                    !caps.maliExists -> GpuPipeGate(pipe, false, "Requires ARM Mali chip")
                    !caps.maliRw -> GpuPipeGate(pipe, false, "Mali GPU access blocked by Android")
                    !vaultSupported -> GpuPipeGate(pipe, false, "GPU vaults are not supported on this distro tier")
                    !hasPanvkVault -> GpuPipeGate(pipe, false, "Mali driver pack not downloaded yet")
                    else -> GpuPipeGate(pipe, true, null)
                }
                GpuPipe.VENUS_ZINK -> when {
                    !caps.hasVulkan11 -> GpuPipeGate(pipe, false, "Requires Android Vulkan 1.1+")
                    !caps.hasVirglServer -> GpuPipeGate(pipe, false, "Universal 3D bridge not included")
                    else -> GpuPipeGate(pipe, true, null)
                }
                GpuPipe.VIRGL -> when {
                    !caps.hasGles30 -> GpuPipeGate(pipe, false, "Requires OpenGL ES 3.0+")
                    !caps.hasVirglServer -> GpuPipeGate(pipe, false, "Universal 3D bridge not included")
                    else -> GpuPipeGate(pipe, true, null)
                }
                GpuPipe.SOFTWARE -> GpuPipeGate(pipe, true, null)
            }
        }
    }

    fun computeFingerprint(abiKey: String, vaultManager: GpuVaultManager): String {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val virglLen = File(nativeDir, "libvirglserver.so").takeIf { it.isFile }?.length() ?: 0L
        val hwcLen = File(nativeDir, "libentropic_hwc.so").takeIf { it.isFile }?.length() ?: 0L
        val kgslTag = vaultManager.getVaultTag(abiKey, "kgsl").orEmpty()
        val panvkTag = vaultManager.getVaultTag(abiKey, "panvk").orEmpty()
        val raw = "hwc-v2|${Build.FINGERPRINT}|$abiKey|$kgslTag|$panvkTag|$virglLen|$hwcLen"
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(raw.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
    }

    fun formatReport(
        caps: DeviceCaps,
        abiKey: String,
        vaultManager: GpuVaultManager,
        vaultSupported: Boolean = true
    ): String {
        val gates = evaluateGpuGates(caps, abiKey, vaultManager, vaultSupported)
        val gpuChip = when {
            caps.kgslRw -> "Snapdragon Adreno${caps.socGpuDetail.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""} — Direct KGSL ready"
            caps.maliRw -> "ARM Mali${caps.socGpuDetail.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""} — Direct Mali ready"
            caps.kgslExists -> "Snapdragon Adreno (Restricted)"
            caps.maliExists -> "ARM Mali (Restricted)"
            else -> "Standard Android Graphics"
        }
        return buildString {
            appendLine("Phone: ${caps.manufacturer} ${caps.model} • Android ${Build.VERSION.RELEASE} • ${caps.nativeRefreshHz}Hz Panel")
            appendLine(String.format(Locale.US, "Memory: %.1f GB total (%.1f GB free) — %s", caps.totalRamGb, caps.availRamGb, caps.ramTier.label))
            appendLine(String.format(Locale.US, "Storage: %.1f GB free", caps.freeStorageGb))
            appendLine("Graphics Chip: $gpuChip")
            appendLine("Display Engine: ${if (caps.hasHwcEngine) "Native ASurfaceControl HWC + NEON/Vulkan" else "WebView Floor Only"}")
            appendLine("Fast CPU Cores: ${caps.perfCoreCount} of ${caps.totalCpuCount} (cores ${caps.perfCoreMask})")
            if (caps.hardBlockReason != null) appendLine("Blocker: ${caps.hardBlockReason}")
            if (caps.guiBlockReason != null) appendLine("Notice: ${caps.guiBlockReason}")
            appendLine("")
            appendLine("Available Graphics Modes:")
            gates.forEach { g ->
                val state = if (g.unlocked) "Ready" else "Locked"
                val reason = g.blockerReason?.let { " — $it" } ?: ""
                appendLine("  • R${g.pipe.priorityRung} ${g.pipe.displayLabel}: $state$reason")
            }
        }.trimEnd()
    }

    fun queryNativeRefreshHz(): Int = runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val hz = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode?.refreshRate ?: 60f
        hz.toInt().coerceIn(30, 240)
    }.getOrDefault(60)

    /**
     * Queries the device's real physical display panel dimensions and computes an exact-aspect,
     * 8px-aligned, Qualcomm single-SSPP HWC-safe native framebuffer geometry (capped at 2560px
     * long edge so ASurfaceControl/AHardwareBuffer overlay allocation and Xvfb never fail).
     */
    fun queryNativeDisplayProfile(): NativeDisplayProfile {
        val hz = queryNativeRefreshHz()
        val rawPair = runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val mode = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode
            if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                mode.physicalWidth to mode.physicalHeight
            } else {
                val m = context.resources.displayMetrics
                m.widthPixels to m.heightPixels
            }
        }.getOrElse { 1920 to 1080 }

        val physHi = maxOf(rawPair.first, rawPair.second).coerceAtLeast(800)
        val physLo = minOf(rawPair.first, rawPair.second).coerceAtLeast(480)
        val maxSafeLong = 2560
        val (scaledW, scaledH) = if (physHi > maxSafeLong) {
            val scale = maxSafeLong.toDouble() / physHi.toDouble()
            maxSafeLong to (physLo * scale).toInt()
        } else {
            physHi to physLo
        }
        val safeW = ((scaledW / 8) * 8).coerceIn(640, maxSafeLong)
        val safeH = ((scaledH / 8) * 8).coerceIn(480, 1600)
        val recDpi = when {
            safeW >= 2200 -> 144
            safeW >= 1600 -> 120
            else -> 96
        }
        return NativeDisplayProfile(
            physicalWidth = physHi,
            physicalHeight = physLo,
            safeWidth = safeW,
            safeHeight = safeH,
            recommendedDpi = recDpi,
            refreshHz = hz
        )
    }

    // SoC identity is a per-boot hardware invariant: probe libuproot.so once per process and cache.
    // probe() runs on the main thread from ConsoleActivity.refreshAllUi() and LandingActivity
    // .renderLaunchpad(), each re-triggered every ~1.5s by DistroStateHub polling — re-forking the
    // gpud child on every tick stalled the UI thread up to 800ms per poll (ANR risk). A failed
    // probe is retried only after SOC_PROBE_RETRY_MS so a transient stall can't poison the cache
    // for the whole process lifetime.
    // R4: the cache lives in the COMPANION — callers construct fresh HardwareProbe instances
    // (e.g. SystemsQuickSwitcher per dropdown open), and an instance field made each of them
    // re-pay the blocking probe instead of sharing the per-process result.
    private fun probeSocViaGpud(uprootBin: File): JSONObject? {
        cachedSocJson?.let { return it }
        val now = SystemClock.elapsedRealtime()
        if (lastSocProbeFailureMs != 0L && (now - lastSocProbeFailureMs) < SOC_PROBE_RETRY_MS) return null
        val json = runCatching {
            val proc = ProcessBuilder(uprootBin.absolutePath, "--probe-soc", "--json")
                .redirectErrorStream(true)
                .start()
            if (!proc.waitFor(800L, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
                return@runCatching null
            }
            val text = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            val jsonStart = text.indexOf('{')
            if (jsonStart < 0) return@runCatching null
            JSONObject(text.substring(jsonStart))
        }.getOrNull()
        if (json != null) {
            cachedSocJson = json
        } else {
            lastSocProbeFailureMs = now
        }
        return json
    }

    private fun detectOemProfile(mfg: String, brand: String): OemProfile {
        val id = "$mfg $brand".lowercase(Locale.US)
        return when {
            id.contains("samsung") -> OemProfile.SAMSUNG
            id.contains("honor") || id.contains("huawei") -> OemProfile.HONOR_HUAWEI
            id.contains("xiaomi") || id.contains("poco") || id.contains("redmi") -> OemProfile.XIAOMI_POCO
            else -> OemProfile.GENERIC
        }
    }

    private fun isNodeReadWritable(file: File): Boolean = runCatching {
        Os.access(file.absolutePath, OsConstants.R_OK or OsConstants.W_OK)
    }.getOrElse {
        file.canRead() && file.canWrite()
    }

    private fun queryVulkanFeatureVersion(): Int {
        val features = context.packageManager.systemAvailableFeatures
        val vk = features.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
        return vk?.version ?: 0
    }

    private fun detectPerfCoreCluster(cpuCount: Int): Pair<String, Int> {
        val freqs = mutableListOf<Pair<Int, Long>>()
        val cpuRoot = File("/sys/devices/system/cpu")
        val cpuRegex = Regex("^cpu(\\d+)$")

        cpuRoot.listFiles()?.forEach { dir ->
            val m = cpuRegex.matchEntire(dir.name) ?: return@forEach
            val idx = m.groupValues[1].toIntOrNull() ?: return@forEach
            val maxFreqFile = File(dir, "cpufreq/cpuinfo_max_freq")
            val freqKhz = runCatching { maxFreqFile.readText().trim().toLong() }.getOrNull()
            if (freqKhz != null && freqKhz > 0L) freqs += idx to freqKhz
        }

        if (freqs.size < 2) {
            return "0-${(cpuCount - 1).coerceAtLeast(0)}" to cpuCount.coerceAtMost(4)
        }

        val minFreq = freqs.minOf { it.second }
        val maxFreq = freqs.maxOf { it.second }
        if (minFreq == maxFreq) {
            return "0-${cpuCount - 1}" to cpuCount.coerceAtMost(4)
        }

        val perfIndices = freqs.filter { it.second > minFreq }.map { it.first }.sorted()
        if (perfIndices.isEmpty()) {
            return "0-${cpuCount - 1}" to cpuCount.coerceAtMost(4)
        }
        return formatCoreMask(perfIndices) to perfIndices.size
    }

    private fun formatCoreMask(sortedCores: List<Int>): String {
        val parts = mutableListOf<String>()
        var start = sortedCores.first()
        var prev = start
        for (i in 1 until sortedCores.size) {
            val cur = sortedCores[i]
            if (cur == prev + 1) {
                prev = cur
            } else {
                parts += if (start == prev) "$start" else "$start-$prev"
                start = cur
                prev = cur
            }
        }
        parts += if (start == prev) "$start" else "$start-$prev"
        return parts.joinToString(",")
    }

    companion object {
        // R14 (audit M-4/KR-10): unified with StorageGate's 4.5 GiB (the old decimal
        // 4.5GB was ~4.19 GiB — two different "4.5 GB" thresholds in the same app).
        const val MIN_FREE_STORAGE_BYTES = (4.5 * 1024 * 1024 * 1024).toLong()
        const val MIN_GUI_USABLE_RAM_BYTES = 2_600_000_000L
        const val CONSTRAINED_RAM_CEILING_BYTES = 4_400_000_000L
        const val PRO_RAM_FLOOR_BYTES = 7_700_000_000L
        private const val VULKAN_1_1_VERSION = 0x401000
        private const val SOC_PROBE_RETRY_MS = 30_000L

        /* R4: per-PROCESS SoC-probe cache + failure backoff (see probeSocViaGpud). */
        @Volatile private var cachedSocJson: JSONObject? = null
        @Volatile private var lastSocProbeFailureMs: Long = 0L
    }
}
