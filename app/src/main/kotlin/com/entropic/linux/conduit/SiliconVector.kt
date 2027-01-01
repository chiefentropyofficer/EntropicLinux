package com.entropic.linux.conduit

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaCodecList
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.view.Display
import com.entropic.linux.runtime.DeviceCaps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Reductionist 9-slot hardware dependency order (topological DAG).
 * Every GPU/chipset is decomposed into independent measurable hardware subsystems
 * rather than monolithic marketing names.
 */
enum class CtorSlot(val index: Int, val shortTag: String, val label: String) {
    KMD_BUS(0, "KMD", "Kernel GPU Bus"),
    UMA_MEMORY(1, "UMA", "Memory & Cache"),
    SHADER_FRONTEND(2, "ICD", "GPU Shader ICD"),
    TILE_BINNING(3, "GMEM", "Tile Binning / Glovebox"),
    COMPRESSION_TILING(4, "UBWC", "Texture Compression"),
    GL_TRANSLATOR(5, "GL", "OpenGL Translator"),
    WSI_PRESENT(6, "WSI", "Display Presentation"),
    MEDIA_DSP(7, "DSP", "Hardware Video DSP"),
    AUDIO_STREAM(8, "AUD", "Audio & Stream Pacer");

    companion object {
        val ordered: List<CtorSlot> = values().sortedBy { it.index }
        fun fromName(name: String): CtorSlot? = values().firstOrNull { it.name == name }
    }
}

enum class ProbeKernelId {
    NONE,
    K1_SHADER_CORE,
    K2_TILE_BINNING,
    K3_COMPRESSION_UBWC,
    K4_GL_TRANSLATOR,
    K5_WSI_PIXEL,
    K5_DMABUF_STRIDE
}

enum class CapToken {
    KMD_KGSL_LIVE,
    KMD_KGSL_LEGACY,
    KMD_MALI_LIVE,
    KMD_DRM_LIVE,
    KMD_CPU_ONLY,
    RAM_FULL_DESKTOP_4GB,
    VAULT_KGSL_READY,
    VAULT_PANVK_READY,
    ICD_VULKAN_HW,
    ICD_GL_DIRECT_HW,
    ICD_SOFTWARE_ONLY,
    BINNING_VERIFIED,
    COMPRESSION_VERIFIED,
    GL_TRANSLATOR_HW,
    GL_TRANSLATOR_SW,
    WSI_X11_VERIFIED,
    WSI_WAYLAND_SHM_VERIFIED,
    WSI_DMABUF_VERIFIED,
    WSI_WEBVIEW_ONLY,
    MEDIA_HW_READY,
    AUDIO_48K_READY
}

/**
 * Pure measured physical hardware vector — zero device/phone/chip-name switch logic.
 */
data class SiliconVector(
    // Tier P1: Host Kernel, CPU, Memory, Display, Media
    val kernelMajor: Int = 5,
    val kernelMinor: Int = 15,
    val kernelRelease: String = "",
    val pageSizeBytes: Int = 4096,
    val totalRamMb: Int = 4096,
    val availRamMb: Int = 1536,
    val totalCpuCount: Int = 8,
    val perfCoreMask: String = "4-7",
    val perfCoreCount: Int = 4,
    val l1dKb: Int = 0,
    val l2Kb: Int = 0,
    val l3Kb: Int = 0,
    val androidApi: Int = Build.VERSION.SDK_INT,
    val hzMin: Int = 60,
    val hzMax: Int = 60,
    val isVrrLtpo: Boolean = false,
    val audioRateHz: Int = 48000,
    val audioBurstFrames: Int = 240,
    val hwDecoders: List<String> = emptyList(),
    val hwEncoders: List<String> = emptyList(),
    val hasHwcEngine: Boolean = true,
    val hasKgslVault: Boolean = false,
    val hasPanvkVault: Boolean = false,
    val hasTermuxVa: Boolean = false,
    val hasXvfb: Boolean = false,
    val hasEglProxy: Boolean = false,
    val kgslVaultLibPath: String = "",
    val kgslVaultDriPath: String = "",
    val kgslVaultIcdPath: String = "",
    val panvkVaultLibPath: String = "",
    val panvkVaultDriPath: String = "",
    val panvkVaultIcdPath: String = "",
    val abiKey: String = "",
    val requestedDriverWire: String = "auto",
    // Tier P2: Direct Kernel ABI Introspection (entropic-cube-bench --probe-silicon)
    val kmdBus: String = "none",          // kgsl | mali_kbase | drm_render | none
    val kmdAllocOk: Boolean = false,
    val kmdAllocErrno: Int = 0,
    val kmdLegacyOnly: Boolean = false,
    val chipIdHex: String = "0x00000000",
    val gpuId: Int = 0,
    val mmuEnabled: Boolean = false,
    val gmemBytes: Long = 0L,
    val sysfsModel: String = "",
    val sysfsMaxClk: String = "",
    val maliMajor: Int = 0,
    val maliMinor: Int = 0,
    val arm64HwcapHex: String = "0x0",
    val arm64Hwcap2Hex: String = "0x0",
    val memfdOk: Boolean = true,
    val dmaHeapOk: Boolean = false,
    // Tier P3: Direct Vulkan Physical Device Vector
    val vkApiHex: String = "0x0",
    val vkVendorHex: String = "0x0",
    val vkDeviceHex: String = "0x0",
    val vkDriverId: Int = 0,
    val vkMaxDim2d: Int = 0,
    val vkMaxSharedMem: Int = 0,
    val vkSubgroupSize: Int = 0,
    val vkUmaCoherent: Boolean = false,
    val vkExtMask: Long = 0L,
    val vkName: String = "",
    val vkDriverInfo: String = "",
    // Runtime empirical DMA-BUF stride alignment discovered by K5_DMABUF_STRIDE
    val dmabufExportOk: Boolean = false,
    val dmabufPitchAlignBytes: Int = 256
) {
    val meetsFullDesktopRamGate: Boolean get() = totalRamMb >= 3800 // 4 GB nominal Android RAM reports ~3.7-3.9 GiB usable
    val hasVkExtMemFd: Boolean get() = (vkExtMask and (1L shl 0)) != 0L
    val hasVkDmabufExt: Boolean get() = (vkExtMask and (1L shl 1)) != 0L
    val hasVkDrmModExt: Boolean get() = (vkExtMask and (1L shl 2)) != 0L
    val hasHwVideoCodecs: Boolean get() = hwDecoders.isNotEmpty() || hwEncoders.isNotEmpty()
    val hasHardwareGpuNode: Boolean get() = kmdBus != "none" && kmdAllocOk

    fun toJson(): JSONObject = JSONObject().apply {
        put("kernel_major", kernelMajor)
        put("kernel_minor", kernelMinor)
        put("kernel_release", kernelRelease)
        put("page_size", pageSizeBytes)
        put("total_ram_mb", totalRamMb)
        put("avail_ram_mb", availRamMb)
        put("cpus", totalCpuCount)
        put("perf_cores", perfCoreMask)
        put("perf_count", perfCoreCount)
        put("l1d_kb", l1dKb)
        put("l2_kb", l2Kb)
        put("l3_kb", l3Kb)
        put("android_api", androidApi)
        put("hz_min", hzMin)
        put("hz_max", hzMax)
        put("vrr_ltpo", isVrrLtpo)
        put("audio_rate_hz", audioRateHz)
        put("audio_burst_frames", audioBurstFrames)
        put("hw_decoders", JSONArray(hwDecoders))
        put("hw_encoders", JSONArray(hwEncoders))
        put("has_hwc", hasHwcEngine)
        put("has_kgsl_vault", hasKgslVault)
        put("has_panvk_vault", hasPanvkVault)
        put("has_termuxva", hasTermuxVa)
        put("has_xvfb", hasXvfb)
        put("has_egl_proxy", hasEglProxy)
        put("abi_key", abiKey)
        put("requested_driver", requestedDriverWire)
        put("kmd_bus", kmdBus)
        put("kmd_alloc_ok", kmdAllocOk)
        put("kmd_alloc_errno", kmdAllocErrno)
        put("kmd_legacy_only", kmdLegacyOnly)
        put("chip_id", chipIdHex)
        put("gpu_id", gpuId)
        put("mmu_enabled", mmuEnabled)
        put("gmem_bytes", gmemBytes)
        put("sysfs_model", sysfsModel)
        put("sysfs_maxclk", sysfsMaxClk)
        put("mali_major", maliMajor)
        put("mali_minor", maliMinor)
        put("hwcap", arm64HwcapHex)
        put("hwcap2", arm64Hwcap2Hex)
        put("memfd_ok", memfdOk)
        put("dma_heap_ok", dmaHeapOk)
        put("vk_api", vkApiHex)
        put("vk_vendor", vkVendorHex)
        put("vk_device", vkDeviceHex)
        put("vk_driver_id", vkDriverId)
        put("vk_max_dim2d", vkMaxDim2d)
        put("vk_max_shared", vkMaxSharedMem)
        put("vk_subgroup", vkSubgroupSize)
        put("vk_uma_coherent", vkUmaCoherent)
        put("vk_ext_mask", "0x${vkExtMask.toString(16)}")
        put("vk_name", vkName)
        put("vk_driver_info", vkDriverInfo)
        put("dmabuf_export_ok", dmabufExportOk)
        put("dmabuf_pitch_align", dmabufPitchAlignBytes)
    }

    fun compactSummary(): String {
        val gmemKb = gmemBytes / 1024L
        val gpuLabel = vkName.ifBlank { sysfsModel.ifBlank { kmdBus.uppercase(Locale.US) } }
        return buildString {
            append("$gpuLabel • KMD=$kmdBus(alloc=$kmdAllocOk) • chip=$chipIdHex")
            if (gmemKb > 0) append(" • GMEM=${gmemKb}KB")
            append(" • Kernel $kernelMajor.$kernelMinor • ${pageSizeBytes / 1024}KB pg")
            append(" • ${totalRamMb}MB RAM • ${hzMin}–${hzMax}Hz")
            if (isVrrLtpo) append(" VRR")
            append(" • HWCodecs=${hwDecoders.size}D/${hwEncoders.size}E")
        }
    }

    companion object {
        fun fromJson(o: JSONObject): SiliconVector {
            fun strList(key: String): List<String> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val extStr = o.optString("vk_ext_mask", "0x0").removePrefix("0x")
            return SiliconVector(
                kernelMajor = o.optInt("kernel_major", 5),
                kernelMinor = o.optInt("kernel_minor", 15),
                kernelRelease = o.optString("kernel_release", ""),
                pageSizeBytes = o.optInt("page_size", 4096),
                totalRamMb = o.optInt("total_ram_mb", 4096),
                availRamMb = o.optInt("avail_ram_mb", 1536),
                totalCpuCount = o.optInt("cpus", 8),
                perfCoreMask = o.optString("perf_cores", "4-7"),
                perfCoreCount = o.optInt("perf_count", 4),
                l1dKb = o.optInt("l1d_kb", 0),
                l2Kb = o.optInt("l2_kb", 0),
                l3Kb = o.optInt("l3_kb", 0),
                androidApi = o.optInt("android_api", Build.VERSION.SDK_INT),
                hzMin = o.optInt("hz_min", 60),
                hzMax = o.optInt("hz_max", 60),
                isVrrLtpo = o.optBoolean("vrr_ltpo", false),
                audioRateHz = o.optInt("audio_rate_hz", 48000),
                audioBurstFrames = o.optInt("audio_burst_frames", 240),
                hwDecoders = strList("hw_decoders"),
                hwEncoders = strList("hw_encoders"),
                hasHwcEngine = o.optBoolean("has_hwc", true),
                hasKgslVault = o.optBoolean("has_kgsl_vault", false),
                hasPanvkVault = o.optBoolean("has_panvk_vault", false),
                hasTermuxVa = o.optBoolean("has_termuxva", false),
                hasXvfb = o.optBoolean("has_xvfb", false),
                hasEglProxy = o.optBoolean("has_egl_proxy", false),
                abiKey = o.optString("abi_key", ""),
                requestedDriverWire = o.optString("requested_driver", "auto"),
                kmdBus = o.optString("kmd_bus", "none"),
                kmdAllocOk = o.optBoolean("kmd_alloc_ok", false),
                kmdAllocErrno = o.optInt("kmd_alloc_errno", 0),
                kmdLegacyOnly = o.optBoolean("kmd_legacy_only", false),
                chipIdHex = o.optString("chip_id", "0x00000000"),
                gpuId = o.optInt("gpu_id", 0),
                mmuEnabled = o.optBoolean("mmu_enabled", false),
                gmemBytes = o.optLong("gmem_bytes", 0L),
                sysfsModel = o.optString("sysfs_model", ""),
                sysfsMaxClk = o.optString("sysfs_maxclk", ""),
                maliMajor = o.optInt("mali_major", 0),
                maliMinor = o.optInt("mali_minor", 0),
                arm64HwcapHex = o.optString("hwcap", "0x0"),
                arm64Hwcap2Hex = o.optString("hwcap2", "0x0"),
                memfdOk = o.optBoolean("memfd_ok", true),
                dmaHeapOk = o.optBoolean("dma_heap_ok", false),
                vkApiHex = o.optString("vk_api", "0x0"),
                vkVendorHex = o.optString("vk_vendor", "0x0"),
                vkDeviceHex = o.optString("vk_device", "0x0"),
                vkDriverId = o.optInt("vk_driver_id", 0),
                vkMaxDim2d = o.optInt("vk_max_dim2d", 0),
                vkMaxSharedMem = o.optInt("vk_max_shared", 0),
                vkSubgroupSize = o.optInt("vk_subgroup", 0),
                vkUmaCoherent = o.optBoolean("vk_uma_coherent", false),
                vkExtMask = extStr.toLongOrNull(16) ?: 0L,
                vkName = o.optString("vk_name", ""),
                vkDriverInfo = o.optString("vk_driver_info", ""),
                dmabufExportOk = o.optBoolean("dmabuf_export_ok", false),
                dmabufPitchAlignBytes = o.optInt("dmabuf_pitch_align", 256)
            )
        }

        /** Tier P1: Zero-spawn host Android + OS + Sysfs hardware introspection. */
        fun collectHostTierP1(
            context: Context,
            caps: DeviceCaps,
            abiKey: String,
            requestedDriverWire: String,
            rootfsDir: File,
            kgslVaultReady: Boolean,
            kgslLibPath: String,
            kgslDriPath: String,
            kgslIcdPath: String,
            panvkVaultReady: Boolean,
            panvkLibPath: String,
            panvkDriPath: String,
            panvkIcdPath: String
        ): SiliconVector {
            val uname = runCatching { Os.uname().release }.getOrDefault("")
            val kParts = Regex("^(\\d+)\\.(\\d+)").find(uname)
            val kMaj = kParts?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 5
            val kMin = kParts?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 15
            val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }
                .getOrDefault(4096).coerceAtLeast(4096)

            // Parse L1d/L2/L3 cache sizes from perf core or cpu0 sysfs if readable
            var l1d = 0; var l2 = 0; var l3 = 0
            val cacheRoot = File("/sys/devices/system/cpu/cpu0/cache")
            runCatching {
                cacheRoot.listFiles()?.forEach { idxDir ->
                    if (!idxDir.name.startsWith("index")) return@forEach
                    val lvl = File(idxDir, "level").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0
                    val typ = File(idxDir, "type").takeIf { it.isFile }?.readText()?.trim().orEmpty()
                    val szTxt = File(idxDir, "size").takeIf { it.isFile }?.readText()?.trim().orEmpty()
                    val kb = parseCacheKb(szTxt)
                    when {
                        lvl == 1 && (typ.equals("Data", true) || typ.equals("Unified", true)) -> if (kb > l1d) l1d = kb
                        lvl == 2 -> if (kb > l2) l2 = kb
                        lvl == 3 -> if (kb > l3) l3 = kb
                    }
                }
            }

            // Supported panel refresh rates & LTPO VRR detection
            var hzMin = caps.nativeRefreshHz
            var hzMax = caps.nativeRefreshHz
            runCatching {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val modes = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes
                if (!modes.isNullOrEmpty()) {
                    val rates = modes.map { it.refreshRate.toInt().coerceIn(30, 240) }
                    hzMin = rates.minOrNull() ?: caps.nativeRefreshHz
                    hzMax = rates.maxOrNull() ?: caps.nativeRefreshHz
                }
            }

            // Audio native sample rate & burst frames
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val audioRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
            val audioBurst = am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 240

            // Hardware MediaCodec scan (vendor-agnostic: Qualcomm c2.qti, Exynos c2.exynos, MTK c2.mtk, etc.)
            val hwDec = linkedSetOf<String>()
            val hwEnc = linkedSetOf<String>()
            runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                for (info in list.codecInfos) {
                    val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isSoftwareOnly else {
                        val n = info.name.lowercase(Locale.US)
                        n.startsWith("omx.google.") || n.startsWith("c2.android.")
                    }
                    if (isSw) continue
                    val video = info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) }
                    if (!video) continue
                    if (info.isEncoder) hwEnc += info.name else hwDec += info.name
                }
            }

            // Capability probing must reflect what the guest can actually load: the termuxva
            // VA-API driver is a separate DRI driver binary, NOT part of the KGSL GL vault.
            // Treating a mere vault presence as hasTermuxVa fabricated hardware VA-API and
            // sealed adapters advertising ENTROPIC_VAAPI_ENABLE=1 with no guest driver.
            val hasTermuxVa = listOf(
                File(rootfsDir, "usr/lib/aarch64-linux-gnu/dri/termuxva_drv_video.so"),
                File(rootfsDir, "usr/lib/dri/termuxva_drv_video.so")
            ).any { it.exists() }

            val hasXvfb = File(rootfsDir, "usr/bin/Xvfb").exists()
            val hasEglProxy = File(rootfsDir, "usr/local/lib/libEGL_entropic.so").exists()

            val initialBus = when {
                caps.kgslRw -> "kgsl"
                caps.maliRw -> "mali_kbase"
                File("/dev/dri/renderD128").canRead() -> "drm_render"
                else -> "none"
            }

            return SiliconVector(
                kernelMajor = kMaj,
                kernelMinor = kMin,
                kernelRelease = uname,
                pageSizeBytes = pageSize,
                totalRamMb = (caps.totalRamBytes / (1024L * 1024L)).toInt().coerceAtLeast(512),
                availRamMb = (caps.availRamBytes / (1024L * 1024L)).toInt().coerceAtLeast(256),
                totalCpuCount = caps.totalCpuCount,
                perfCoreMask = caps.perfCoreMask,
                perfCoreCount = caps.perfCoreCount,
                l1dKb = l1d,
                l2Kb = l2,
                l3Kb = l3,
                androidApi = Build.VERSION.SDK_INT,
                hzMin = hzMin,
                hzMax = hzMax,
                isVrrLtpo = hzMax > hzMin,
                audioRateHz = audioRate,
                audioBurstFrames = audioBurst,
                hwDecoders = hwDec.toList().take(16),
                hwEncoders = hwEnc.toList().take(12),
                hasHwcEngine = caps.hasHwcEngine,
                hasKgslVault = kgslVaultReady,
                hasPanvkVault = panvkVaultReady,
                hasTermuxVa = hasTermuxVa,
                hasXvfb = hasXvfb,
                hasEglProxy = hasEglProxy,
                kgslVaultLibPath = kgslLibPath,
                kgslVaultDriPath = kgslDriPath,
                kgslVaultIcdPath = kgslIcdPath,
                panvkVaultLibPath = panvkLibPath,
                panvkVaultDriPath = panvkDriPath,
                panvkVaultIcdPath = panvkIcdPath,
                abiKey = abiKey,
                requestedDriverWire = requestedDriverWire,
                kmdBus = initialBus,
                kmdAllocOk = caps.kgslRw || caps.maliRw
            )
        }

        private fun parseCacheKb(raw: String): Int {
            val s = raw.trim().uppercase(Locale.US)
            return when {
                s.endsWith("K") -> s.dropLast(1).toIntOrNull() ?: 0
                s.endsWith("M") -> (s.dropLast(1).toIntOrNull() ?: 0) * 1024
                else -> (s.toIntOrNull() ?: 0) / 1024
            }
        }
    }

    /** Merge Tier P2/P3 JSON produced by `entropic-cube-bench --probe-silicon`. */
    fun mergeGuestSiliconJson(j: JSONObject): SiliconVector {
        val extHex = j.optString("vk_ext_mask", "0x0").removePrefix("0x")
        return copy(
            kmdBus = j.optString("kmd_bus", kmdBus).ifBlank { kmdBus },
            kmdAllocOk = j.optInt("kmd_alloc_ok", if (kmdAllocOk) 1 else 0) != 0,
            kmdAllocErrno = j.optInt("kmd_alloc_errno", kmdAllocErrno),
            kmdLegacyOnly = j.optInt("kmd_legacy_only", if (kmdLegacyOnly) 1 else 0) != 0,
            chipIdHex = j.optString("chip_id", chipIdHex),
            gpuId = j.optInt("gpu_id", gpuId),
            mmuEnabled = j.optInt("mmu_enabled", 0) != 0,
            gmemBytes = j.optLong("gmem_bytes", gmemBytes),
            sysfsModel = j.optString("sysfs_model", sysfsModel),
            sysfsMaxClk = j.optString("sysfs_maxclk", sysfsMaxClk),
            maliMajor = j.optInt("mali_major", maliMajor),
            maliMinor = j.optInt("mali_minor", maliMinor),
            pageSizeBytes = j.optInt("page_size", pageSizeBytes).coerceAtLeast(4096),
            arm64HwcapHex = j.optString("hwcap", arm64HwcapHex),
            arm64Hwcap2Hex = j.optString("hwcap2", arm64Hwcap2Hex),
            memfdOk = j.optInt("memfd_ok", 1) != 0,
            dmaHeapOk = j.optInt("dma_heap_ok", 0) != 0,
            vkApiHex = j.optString("vk_api", vkApiHex),
            vkVendorHex = j.optString("vk_vendor", vkVendorHex),
            vkDeviceHex = j.optString("vk_device", vkDeviceHex),
            vkDriverId = j.optInt("vk_driver_id", vkDriverId),
            vkMaxDim2d = j.optInt("vk_max_dim2d", vkMaxDim2d),
            vkMaxSharedMem = j.optInt("vk_max_shared", vkMaxSharedMem),
            vkSubgroupSize = j.optInt("vk_subgroup", vkSubgroupSize),
            vkUmaCoherent = j.optInt("vk_uma_coherent", if (vkUmaCoherent) 1 else 0) != 0,
            vkExtMask = extHex.toLongOrNull(16) ?: vkExtMask,
            vkName = j.optString("vk_name", vkName),
            vkDriverInfo = j.optString("vk_driver_info", vkDriverInfo)
        )
    }
}

/* ==================== BI-DIRECTIONAL GLOVEBOX BINARY IO (BYTE-EXACT TO C) ==================== */

object GloveboxBits {
    const val MAGIC = 0x45474258 // "EGBX"
    const val VERSION = 1
    const val TOTAL_BYTES = 4096
    const val HEADER_BYTES = 64
    const val ENTRY_BYTES = 32
    const val MAX_ENTRIES = 64

    const val SYSMEM = 1 shl 0
    const val NOUBWC = 1 shl 1
    const val UBWC_HINT = 1 shl 2
    const val NO_GLTHREAD = 1 shl 3
    const val SYNC_READBACK = 1 shl 4

    fun describeMask(mask: Int): String {
        if (mask == 0) return "None (Peak Native)"
        val parts = mutableListOf<String>()
        if ((mask and SYSMEM) != 0) parts += "SYSMEM"
        if ((mask and NOUBWC) != 0) parts += "NOUBWC"
        if ((mask and UBWC_HINT) != 0) parts += "UBWC_HINT"
        if ((mask and NO_GLTHREAD) != 0) parts += "NO_GLTHREAD"
        if ((mask and SYNC_READBACK) != 0) parts += "SYNC_READBACK"
        return parts.joinToString(" | ")
    }

    fun fnv1a32(name: String): Int {
        var h = 0x811c9dc5.toInt()
        for (b in name.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and 0xFF)
            h *= 0x01000193
        }
        return if (h == 0) 1 else h
    }
}

data class GloveboxEntryRecord(
    val commName: String,
    val policyMask: Int,
    val faultMask: Int = 0,
    val faultCount: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("comm", commName)
        put("policy_mask", policyMask)
        put("fault_mask", faultMask)
        put("fault_count", faultCount)
    }

    companion object {
        fun fromJson(o: JSONObject): GloveboxEntryRecord = GloveboxEntryRecord(
            commName = o.optString("comm", ""),
            policyMask = o.optInt("policy_mask", 0),
            faultMask = o.optInt("fault_mask", 0),
            faultCount = o.optInt("fault_count", 0)
        )
    }
}

data class GloveboxSnapshot(
    val globalMask: Int,
    val activeQuarantines: Int,
    val lastFaultNs: Long,
    val entries: List<GloveboxEntryRecord>
)

object GloveboxIo {

    fun writeShm(file: File, globalMask: Int, entries: List<GloveboxEntryRecord>) {
        runCatching {
            file.parentFile?.mkdirs()
            // R6-21: the header must count exactly the entries written — a blank-comm
            // entry (hand-edited/older-schema blueprint JSON) was skipped but counted,
            // making C consumers trusting the count walk a zero-hash hole.
            val writable = entries.filter { it.commName.isNotBlank() }.take(GloveboxBits.MAX_ENTRIES)
            val bb = ByteBuffer.allocate(GloveboxBits.TOTAL_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, GloveboxBits.MAGIC)
            bb.putInt(4, GloveboxBits.VERSION)
            bb.putInt(8, globalMask)
            bb.putInt(12, writable.size)
            bb.putLong(16, 0L)

            writable.forEachIndexed { idx, e ->
                val base = GloveboxBits.HEADER_BYTES + idx * GloveboxBits.ENTRY_BYTES
                bb.putInt(base + 0, GloveboxBits.fnv1a32(e.commName))
                bb.putInt(base + 4, e.policyMask)
                bb.putInt(base + 8, e.faultMask)
                bb.putInt(base + 12, e.faultCount)
                val nameBytes = e.commName.toByteArray(Charsets.UTF_8)
                val n = nameBytes.size.coerceAtMost(15)
                for (i in 0 until n) bb.put(base + 16 + i, nameBytes[i])
                bb.put(base + 16 + n, 0)
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(bb.array())
            Os.chmod(tmp.absolutePath, 0x180) // 0600 owner-only (PRoot runs as same app UID)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return@runCatching
            }
        }
    }

    fun readShm(file: File): GloveboxSnapshot? {
        if (!file.isFile || file.length() < GloveboxBits.TOTAL_BYTES) return null
        return runCatching {
            val raw = ByteArray(GloveboxBits.TOTAL_BYTES)
            RandomAccessFile(file, "r").use { it.readFully(raw) }
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) != GloveboxBits.MAGIC) return@runCatching null
            val gMask = bb.getInt(8)
            val active = bb.getInt(12)
            val lastNs = bb.getLong(16)
            val list = mutableListOf<GloveboxEntryRecord>()
            for (i in 0 until GloveboxBits.MAX_ENTRIES) {
                val base = GloveboxBits.HEADER_BYTES + i * GloveboxBits.ENTRY_BYTES
                val h = bb.getInt(base)
                if (h == 0) continue
                val pol = bb.getInt(base + 4)
                val flt = bb.getInt(base + 8)
                val cnt = bb.getInt(base + 12)
                val sb = StringBuilder(16)
                for (k in 0 until 16) {
                    val c = raw[base + 16 + k].toInt() and 0xFF
                    if (c == 0) break
                    sb.append(c.toChar())
                }
                val name = sb.toString().ifBlank { "hash_${h.toUInt().toString(16)}" }
                list += GloveboxEntryRecord(name, pol, flt, cnt)
            }
            GloveboxSnapshot(gMask, active, lastNs, list)
        }.getOrNull()
    }
}
