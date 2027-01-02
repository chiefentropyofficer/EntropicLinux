package com.entropic.linux.conduit

import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.GpuPipe

/**
 * Atomic, statically typed constructor primitive ("sub-cube") for one hardware subsystem slot.
 * Parameter placeholders ({{VRAM_MB}}, {{TU_DEBUG}}, {{GLTHREAD}}, etc.) are filled deterministically
 * by ConduitCubeCompiler.
 */
data class CtorRecipe(
    val id: String,
    val slot: CtorSlot,
    val vendorPackId: String,
    val title: String,
    val description: String,
    val priority: Int,
    val requires: (SiliconVector, Set<CapToken>) -> Boolean,
    val provides: Set<CapToken> = emptySet(),
    val conflictsWith: Set<String> = emptySet(),
    val envSet: Map<String, String> = emptyMap(),
    val envCsvAppend: Map<String, String> = emptyMap(),   // Composable comma-lists e.g. TU_DEBUG
    val envUnset: Set<String> = emptySet(),
    val driconfOpts: Map<String, String> = emptyMap(),
    val gloveboxGlobalMask: Int = 0,
    val gloveboxScopedEntries: List<GloveboxEntryRecord> = emptyList(),
    val probeKernel: ProbeKernelId = ProbeKernelId.NONE,
    val requireHwRendererName: Boolean = false,
    val weightPoints: Int = 0,
    val realizationRatio: Double = 1.0,
    val mapsToGpuPipe: GpuPipe? = null,
    val mapsToDisplayDriver: DisplayDriver? = null
)

/**
 * Drag-and-drop SiliconPack SPI.
 * Shipping v1.0.0: QualcommKgslPack + UniversalFloorPack.
 * Post-1.0.0 drop-in templates: ArmMaliPanvkPack, ExynosXclipsePack (add vendor vault + recipes here
 * without modifying the solver, HWC engine, or display drivers).
 */
interface SiliconPack {
    val packId: String
    val vendorLabel: String
    fun matches(vec: SiliconVector): Boolean
    fun recipesForSlot(slot: CtorSlot, vec: SiliconVector): List<CtorRecipe>
}

object ConduitRecipeRegistry {

    private val packs: List<SiliconPack> = listOf(
        QualcommKgslPack,
        ArmMaliPanvkPack,
        ExynosXclipsePack,
        UniversalFloorPack
    )

    fun activePacksFor(vec: SiliconVector): List<SiliconPack> =
        packs.filter { it.matches(vec) }

    fun candidatesForSlot(slot: CtorSlot, vec: SiliconVector): List<CtorRecipe> {
        val seen = LinkedHashMap<String, CtorRecipe>()
        for (p in activePacksFor(vec)) {
            for (r in p.recipesForSlot(slot, vec)) {
                seen.putIfAbsent(r.id, r)
            }
        }
        return seen.values.sortedByDescending { it.priority }
    }

    fun allRecipesForWorkbench(vec: SiliconVector): Map<CtorSlot, List<CtorRecipe>> =
        CtorSlot.ordered.associateWith { slot -> candidatesForSlot(slot, vec) }

    fun findById(id: String, vec: SiliconVector): CtorRecipe? =
        CtorSlot.ordered.firstNotNullOfOrNull { s -> candidatesForSlot(s, vec).firstOrNull { it.id == id } }

    val HW_GPU_RECIPE_IDS = setOf(
        // R14 (audit CC-4): removed phantom "ICD_XCLIPSE_VK" — no recipe with that id
        // exists in the registry (grep-verified); it could never match anything.
        "ICD_TURNIP_KGSL", "ICD_FREEDRENO_KGSL", "ICD_PANVK_MALI",
        "GMEM_FULL", "GMEM_GLOVEBOX_SPLIT", "SYSMEM_CONTAINED",
        "UBWC_NATIVE", "UBWC_TP_HINT", "UBWC_DISABLED",
        "GL_ZINK_THREADED", "GL_ZINK_SINGLE", "GL_FREEDRENO_DIRECT"
    )
}

/**
 * Qualcomm Snapdragon / KGSL Reductionist Pack.
 * Zero marketing-SKU buckets (no A618/A710/A720/A830 hardcoding): every constructor activates
 * strictly on measured SiliconVector properties + K1..K5 hardware verdicts.
 */
object QualcommKgslPack : SiliconPack {
    override val packId = "qualcomm_kgsl"
    override val vendorLabel = "Qualcomm Snapdragon (KGSL)"

    override fun matches(vec: SiliconVector): Boolean = vec.kmdBus == "kgsl"

    override fun recipesForSlot(slot: CtorSlot, vec: SiliconVector): List<CtorRecipe> = when (slot) {
        CtorSlot.KMD_BUS -> listOf(
            CtorRecipe(
                id = "KMD_KGSL_GPUOBJ",
                slot = CtorSlot.KMD_BUS,
                vendorPackId = packId,
                title = "KGSL Direct GPUOBJ Conduit",
                description = "Direct /dev/kgsl-3d0 gpuobj allocation & dedup ledger.",
                priority = 100,
                requires = { v, _ -> v.kmdBus == "kgsl" && v.kmdAllocOk && !v.kmdLegacyOnly },
                provides = setOf(CapToken.KMD_KGSL_LIVE),
                weightPoints = 10,
                realizationRatio = 1.0
            ),
            CtorRecipe(
                id = "KMD_KGSL_LEGACY",
                slot = CtorSlot.KMD_BUS,
                vendorPackId = packId,
                title = "KGSL Legacy GPUMEM Conduit",
                description = "Compat /dev/kgsl-3d0 gpumem_alloc_id for older Android 11/12 kernels.",
                priority = 80,
                requires = { v, _ -> v.kmdBus == "kgsl" && v.kmdAllocOk && v.kmdLegacyOnly },
                provides = setOf(CapToken.KMD_KGSL_LIVE, CapToken.KMD_KGSL_LEGACY),
                weightPoints = 10,
                realizationRatio = 0.9
            )
        )

        CtorSlot.SHADER_FRONTEND -> listOf(
            CtorRecipe(
                id = "ICD_TURNIP_KGSL",
                slot = CtorSlot.SHADER_FRONTEND,
                vendorPackId = packId,
                title = "Turnip Vulkan 1.4 ICD (KGSL)",
                description = "Bare-metal open-source Vulkan compiler & command frontend via vault.",
                priority = 100,
                requires = { v, caps ->
                    CapToken.KMD_KGSL_LIVE in caps && v.hasKgslVault && v.kgslVaultIcdPath.isNotBlank() &&
                        v.requestedDriverWire != DisplayDriver.X11_SW_HWC.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WEBVIEW_FLOOR.wireValue
                },
                provides = setOf(CapToken.ICD_VULKAN_HW, CapToken.VAULT_KGSL_READY),
                conflictsWith = setOf("WSI_X11_SAFE_2D", "WSI_WEBVIEW_TOKEN_PTY"),
                envSet = mapOf(
                    "LD_LIBRARY_PATH" to "{{KGSL_LIB_PATH}}",
                    "LIBGL_DRIVERS_PATH" to "{{KGSL_DRI_PATH}}",
                    "LIBVA_DRIVERS_PATH" to "{{KGSL_DRI_PATH}}:/usr/lib/aarch64-linux-gnu/dri",
                    "VK_ICD_FILENAMES" to "{{KGSL_ICD_PATH}}",
                    "VK_DRIVER_FILES" to "{{KGSL_ICD_PATH}}",
                    "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                    "GALLIUM_DRIVER" to "zink",
                    "MESA_VK_WSI_PRESENT_MODE" to "fifo"
                ),
                envCsvAppend = mapOf("TU_DEBUG" to "noconform"),
                envUnset = setOf("LIBGL_ALWAYS_SOFTWARE", "QT_QUICK_BACKEND", "GDK_GL", "GSK_RENDERER"),
                probeKernel = ProbeKernelId.K1_SHADER_CORE,
                requireHwRendererName = true,
                weightPoints = 20,
                realizationRatio = 1.0,
                mapsToGpuPipe = GpuPipe.TURNIP_ZINK
            ),
            CtorRecipe(
                id = "ICD_FREEDRENO_KGSL",
                slot = CtorSlot.SHADER_FRONTEND,
                vendorPackId = packId,
                title = "Freedreno Direct OpenGL (KGSL)",
                description = "Direct Gallium Freedreno GL without Vulkan/Zink translation.",
                priority = 70,
                requires = { v, caps ->
                    CapToken.KMD_KGSL_LIVE in caps && v.hasKgslVault &&
                        v.requestedDriverWire != DisplayDriver.X11_SW_HWC.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WEBVIEW_FLOOR.wireValue
                },
                provides = setOf(CapToken.ICD_GL_DIRECT_HW, CapToken.VAULT_KGSL_READY),
                conflictsWith = setOf("WSI_X11_SAFE_2D", "WSI_WEBVIEW_TOKEN_PTY", "GL_ZINK_THREADED", "GL_ZINK_SINGLE"),
                envSet = mapOf(
                    "LD_LIBRARY_PATH" to "{{KGSL_LIB_PATH}}",
                    "LIBGL_DRIVERS_PATH" to "{{KGSL_DRI_PATH}}",
                    "LIBVA_DRIVERS_PATH" to "{{KGSL_DRI_PATH}}:/usr/lib/aarch64-linux-gnu/dri",
                    "MESA_LOADER_DRIVER_OVERRIDE" to "kgsl",
                    "GALLIUM_DRIVER" to "freedreno"
                ),
                envUnset = setOf("LIBGL_ALWAYS_SOFTWARE", "QT_QUICK_BACKEND", "GDK_GL", "GSK_RENDERER"),
                probeKernel = ProbeKernelId.K1_SHADER_CORE,
                requireHwRendererName = true,
                weightPoints = 20,
                realizationRatio = 0.85,
                mapsToGpuPipe = GpuPipe.FREEDRENO
            )
        )

        CtorSlot.TILE_BINNING -> listOf(
            CtorRecipe(
                id = "GMEM_FULL",
                slot = CtorSlot.TILE_BINNING,
                vendorPackId = packId,
                title = "Full On-Chip GMEM Tile Binning",
                description = "Peak tile-SRAM bandwidth; zero sysmem handicap.",
                priority = 100,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps || CapToken.ICD_GL_DIRECT_HW in caps },
                provides = setOf(CapToken.BINNING_VERIFIED),
                probeKernel = ProbeKernelId.K2_TILE_BINNING,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 1.0
            ),
            CtorRecipe(
                id = "GMEM_GLOVEBOX_SPLIT",
                slot = CtorSlot.TILE_BINNING,
                vendorPackId = packId,
                title = "Glovebox-Scoped GMEM + App Sysmem Quarantine",
                description = "Keeps full GMEM globally while isolating complex MRT/QML apps (e.g. kdenlive) in bidirectional sysmem quarantine.",
                priority = 85,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps },
                provides = setOf(CapToken.BINNING_VERIFIED),
                // Probe verifies sysmem clears K2 cleanly; runtime keeps globalMask=0 and scopes sysmem per-executable!
                envCsvAppend = mapOf("TU_DEBUG_PROBE_ONLY" to "sysmem"),
                gloveboxGlobalMask = 0,
                gloveboxScopedEntries = listOf(
                    GloveboxEntryRecord("kdenlive", GloveboxBits.SYSMEM, 0, 0),
                    GloveboxEntryRecord("melt-7", GloveboxBits.SYSMEM, 0, 0),
                    GloveboxEntryRecord("QtWebEngineProc", GloveboxBits.SYSMEM, 0, 0)
                ),
                probeKernel = ProbeKernelId.K2_TILE_BINNING,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 0.85
            ),
            CtorRecipe(
                id = "SYSMEM_CONTAINED",
                slot = CtorSlot.TILE_BINNING,
                vendorPackId = packId,
                title = "Sysmem Contained Binning",
                description = "Routes all tile passes via sysmem while preserving full Vulkan/GL/VA-API/HWC.",
                priority = 65,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps },
                provides = setOf(CapToken.BINNING_VERIFIED),
                envCsvAppend = mapOf("TU_DEBUG" to "sysmem"),
                gloveboxGlobalMask = GloveboxBits.SYSMEM,
                probeKernel = ProbeKernelId.K2_TILE_BINNING,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 0.65
            )
        )

        CtorSlot.COMPRESSION_TILING -> listOf(
            CtorRecipe(
                id = "UBWC_NATIVE",
                slot = CtorSlot.COMPRESSION_TILING,
                vendorPackId = packId,
                title = "Native UBWC Hardware Compression",
                description = "Zero-override hardware macrotiling & texture decompression.",
                priority = 100,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps || CapToken.ICD_GL_DIRECT_HW in caps },
                provides = setOf(CapToken.COMPRESSION_VERIFIED),
                envUnset = setOf("FD_DEV_FEATURES"),
                probeKernel = ProbeKernelId.K3_COMPRESSION_UBWC,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 1.0
            ),
            CtorRecipe(
                id = "UBWC_TP_HINT",
                slot = CtorSlot.COMPRESSION_TILING,
                vendorPackId = packId,
                title = "UBWC Texture-Pipe Flag Hint",
                description = "Enables enable_tp_ubwc_flag_hint=1 when NPOT decompression CRC fails.",
                priority = 85,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps || CapToken.ICD_GL_DIRECT_HW in caps },
                provides = setOf(CapToken.COMPRESSION_VERIFIED),
                envSet = mapOf("FD_DEV_FEATURES" to "enable_tp_ubwc_flag_hint=1"),
                gloveboxGlobalMask = GloveboxBits.UBWC_HINT,
                probeKernel = ProbeKernelId.K3_COMPRESSION_UBWC,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 0.95
            ),
            CtorRecipe(
                id = "UBWC_DISABLED",
                slot = CtorSlot.COMPRESSION_TILING,
                vendorPackId = packId,
                title = "Linear Uncompressed Surfaces (noubwc)",
                description = "Quarantines UBWC compression while preserving GPU shaders & Vulkan.",
                priority = 60,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps },
                provides = setOf(CapToken.COMPRESSION_VERIFIED),
                envCsvAppend = mapOf("TU_DEBUG" to "noubwc"),
                gloveboxGlobalMask = GloveboxBits.NOUBWC,
                probeKernel = ProbeKernelId.K3_COMPRESSION_UBWC,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 0.70
            )
        )

        CtorSlot.GL_TRANSLATOR -> listOf(
            CtorRecipe(
                id = "GL_ZINK_THREADED",
                slot = CtorSlot.GL_TRANSLATOR,
                vendorPackId = packId,
                title = "Zink GL 4.6 (Lazy Desc + glthread)",
                description = "Multithreaded OpenGL 4.6 over Vulkan 1.4 with async PBO readback.",
                priority = 100,
                requires = { v, caps -> CapToken.ICD_VULKAN_HW in caps && v.totalRamMb >= 3800 },
                provides = setOf(CapToken.GL_TRANSLATOR_HW),
                envSet = mapOf("ZINK_DESCRIPTORS" to "lazy"),
                driconfOpts = mapOf("mesa_glthread" to "true", "vk_x11_override_min_image_count" to "{{MIN_IMG}}"),
                probeKernel = ProbeKernelId.K4_GL_TRANSLATOR,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 1.0
            ),
            CtorRecipe(
                id = "GL_ZINK_SINGLE",
                slot = CtorSlot.GL_TRANSLATOR,
                vendorPackId = packId,
                title = "Zink GL 4.6 (Single-Thread Safe)",
                description = "Disables mesa_glthread while keeping full Turnip+Zink acceleration.",
                priority = 80,
                requires = { _, caps -> CapToken.ICD_VULKAN_HW in caps },
                provides = setOf(CapToken.GL_TRANSLATOR_HW),
                envSet = mapOf("ZINK_DESCRIPTORS" to "lazy"),
                driconfOpts = mapOf("mesa_glthread" to "false", "vk_x11_override_min_image_count" to "3"),
                gloveboxGlobalMask = GloveboxBits.NO_GLTHREAD,
                probeKernel = ProbeKernelId.K4_GL_TRANSLATOR,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 0.88
            ),
            CtorRecipe(
                id = "GL_FREEDRENO_DIRECT",
                slot = CtorSlot.GL_TRANSLATOR,
                vendorPackId = packId,
                title = "Freedreno Gallium Direct GL",
                description = "Native Gallium OpenGL on KGSL without Vulkan translation.",
                priority = 75,
                requires = { _, caps -> CapToken.ICD_GL_DIRECT_HW in caps },
                provides = setOf(CapToken.GL_TRANSLATOR_HW),
                driconfOpts = mapOf("mesa_glthread" to "true"),
                probeKernel = ProbeKernelId.K4_GL_TRANSLATOR,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 0.90
            )
        )

        CtorSlot.MEDIA_DSP -> listOf(
            CtorRecipe(
                id = "MEDIA_TERMUXVA_KGSL",
                slot = CtorSlot.MEDIA_DSP,
                vendorPackId = packId,
                title = "MediaCodec Hardware Video (KGSL VA-API)",
                description = "Hardware H.264/HEVC/VP9 DSP bridge via c2.qti.* MediaCodec.",
                priority = 100,
                requires = { v, caps -> v.hasHwVideoCodecs && v.hasTermuxVa && CapToken.KMD_KGSL_LIVE in caps },
                provides = setOf(CapToken.MEDIA_HW_READY),
                envSet = mapOf("ENTROPIC_VAAPI_ENABLE" to "1", "TERMUX_VA_GPU_BACKEND" to "kgsl"),
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )

        else -> emptyList()
    }
}

/**
 * Post-1.0.0 Drag-and-Drop Template: ARM Mali / MediaTek Dimensity / Tensor (PanVK + Mali kbase).
 * Ready for vault drop-in; activates automatically whenever /dev/mali0 + panvk vault are probed.
 */
object ArmMaliPanvkPack : SiliconPack {
    override val packId = "arm_mali_panvk"
    override val vendorLabel = "ARM Mali / MediaTek (PanVK)"

    override fun matches(vec: SiliconVector): Boolean = vec.kmdBus == "mali_kbase"

    override fun recipesForSlot(slot: CtorSlot, vec: SiliconVector): List<CtorRecipe> = when (slot) {
        CtorSlot.KMD_BUS -> listOf(
            CtorRecipe(
                id = "KMD_MALI_KBASE",
                slot = CtorSlot.KMD_BUS,
                vendorPackId = packId,
                title = "ARM Mali kbase Conduit",
                description = "Direct /dev/mali0 kbase ioctl interface (Valhall / 5th Gen).",
                priority = 100,
                requires = { v, _ -> v.kmdBus == "mali_kbase" && v.kmdAllocOk },
                provides = setOf(CapToken.KMD_MALI_LIVE),
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )
        CtorSlot.SHADER_FRONTEND -> listOf(
            CtorRecipe(
                id = "ICD_PANVK_MALI",
                slot = CtorSlot.SHADER_FRONTEND,
                vendorPackId = packId,
                title = "PanVK Vulkan ICD (Mali)",
                description = "Open-source ARM Mali Vulkan driver + Zink GL.",
                priority = 100,
                requires = { v, caps ->
                    CapToken.KMD_MALI_LIVE in caps && v.hasPanvkVault && v.panvkVaultIcdPath.isNotBlank() &&
                        v.requestedDriverWire != DisplayDriver.X11_SW_HWC.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WEBVIEW_FLOOR.wireValue
                },
                provides = setOf(CapToken.ICD_VULKAN_HW, CapToken.VAULT_PANVK_READY),
                conflictsWith = setOf("WSI_X11_SAFE_2D", "WSI_WEBVIEW_TOKEN_PTY"),
                envSet = mapOf(
                    "LD_LIBRARY_PATH" to "{{PANVK_LIB_PATH}}",
                    "LIBGL_DRIVERS_PATH" to "{{PANVK_DRI_PATH}}",
                    "VK_ICD_FILENAMES" to "{{PANVK_ICD_PATH}}",
                    "VK_DRIVER_FILES" to "{{PANVK_ICD_PATH}}",
                    "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                    "GALLIUM_DRIVER" to "zink"
                ),
                envUnset = setOf("LIBGL_ALWAYS_SOFTWARE", "QT_QUICK_BACKEND"),
                probeKernel = ProbeKernelId.K1_SHADER_CORE,
                requireHwRendererName = true,
                weightPoints = 20,
                realizationRatio = 1.0,
                mapsToGpuPipe = GpuPipe.PANVK_ZINK
            )
        )
        CtorSlot.TILE_BINNING -> listOf(
            CtorRecipe(
                id = "MALI_TILE_NATIVE",
                slot = CtorSlot.TILE_BINNING,
                vendorPackId = packId,
                title = "Mali Hardware Tiler",
                description = "Native Mali hierarchical tiler verified via K2.",
                priority = 95,
                requires = { _, caps -> CapToken.KMD_MALI_LIVE in caps && CapToken.ICD_VULKAN_HW in caps },
                provides = setOf(CapToken.BINNING_VERIFIED),
                probeKernel = ProbeKernelId.K2_TILE_BINNING,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )
        CtorSlot.COMPRESSION_TILING -> listOf(
            CtorRecipe(
                id = "MALI_AFBC_NATIVE",
                slot = CtorSlot.COMPRESSION_TILING,
                vendorPackId = packId,
                title = "ARM AFBC Framebuffer Compression",
                description = "Hardware AFBC verified via K3 NPOT texture sampling.",
                priority = 95,
                requires = { _, caps -> CapToken.KMD_MALI_LIVE in caps && CapToken.ICD_VULKAN_HW in caps },
                provides = setOf(CapToken.COMPRESSION_VERIFIED),
                probeKernel = ProbeKernelId.K3_COMPRESSION_UBWC,
                requireHwRendererName = true,
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )
        else -> emptyList()
    }
}

/**
 * Post-1.0.0 Drag-and-Drop Template: Samsung Exynos Xclipse (AMD RDNA2/3/4 Vulkan).
 */
object ExynosXclipsePack : SiliconPack {
    override val packId = "exynos_xclipse"
    override val vendorLabel = "Samsung Exynos Xclipse (RDNA)"

    override fun matches(vec: SiliconVector): Boolean =
        vec.hwDecoders.any { it.contains("exynos", ignoreCase = true) } && vec.kmdBus != "kgsl"

    override fun recipesForSlot(slot: CtorSlot, vec: SiliconVector): List<CtorRecipe> = when (slot) {
        CtorSlot.MEDIA_DSP -> listOf(
            CtorRecipe(
                id = "MEDIA_TERMUXVA_EXYNOS",
                slot = CtorSlot.MEDIA_DSP,
                vendorPackId = packId,
                title = "Exynos MediaCodec Video DSP",
                description = "Hardware H.264/HEVC via c2.exynos.* MediaCodec.",
                priority = 95,
                requires = { v, _ -> v.hasHwVideoCodecs && v.hasTermuxVa },
                provides = setOf(CapToken.MEDIA_HW_READY),
                envSet = mapOf("ENTROPIC_VAAPI_ENABLE" to "1", "TERMUX_VA_GPU_BACKEND" to "inline"),
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )
        else -> emptyList()
    }
}

/**
 * Universal Silicon-Agnostic Pack (Memory, Display WSI, Audio, Media Inline, & Compatibility 2D Floor).
 * Always active on every device >4 GB RAM (and low-RAM floor) so every chipset shares one unified
 * host presentation bus (libentropic_hwc.so) and guaranteed fallback floor.
 */
object UniversalFloorPack : SiliconPack {
    override val packId = "universal_floor"
    override val vendorLabel = "Entropic Universal Conduit"

    override fun matches(vec: SiliconVector): Boolean = true

    override fun recipesForSlot(slot: CtorSlot, vec: SiliconVector): List<CtorRecipe> = when (slot) {
        CtorSlot.KMD_BUS -> listOf(
            CtorRecipe(
                id = "KMD_CPU_FLOOR",
                slot = CtorSlot.KMD_BUS,
                vendorPackId = packId,
                title = "Universal CPU Software Bus",
                description = "Zero kernel GPU dependency; always boots safely.",
                priority = 10,
                requires = { _, _ -> true },
                provides = setOf(CapToken.KMD_CPU_ONLY),
                weightPoints = 10,
                realizationRatio = 0.25
            )
        )

        CtorSlot.UMA_MEMORY -> listOf(
            CtorRecipe(
                id = "UMA_PRO_STRICT",
                slot = CtorSlot.UMA_MEMORY,
                vendorPackId = packId,
                title = "UMA High-Headroom Ledger (>4GB RAM)",
                description = "Strict VRAM wall, 256-512MB shader cache, perf-core pinning.",
                priority = 100,
                requires = { v, _ -> v.meetsFullDesktopRamGate },
                provides = setOf(CapToken.RAM_FULL_DESKTOP_4GB),
                envSet = mapOf(
                    "ENTROPIC_VRAM_MB" to "{{VRAM_MB}}",
                    "ENTROPIC_SHM_MAX_MB" to "{{SHM_MAX_MB}}",
                    "MESA_SHADER_CACHE_MAX_SIZE" to "{{SHADER_CACHE_MB}}M",
                    "ENTROPIC_PERF_CORES" to "{{PERF_CORES}}",
                    "ENTROPIC_PIN_PERF_CORES" to "1",
                    "VK_ADD_LAYER_PATH" to "/tmp/entropic/vk_layers",
                    "ENABLE_ENTROPIC_VRAM" to "1"
                ),
                weightPoints = 5,
                realizationRatio = 1.0
            ),
            CtorRecipe(
                id = "UMA_COMPACT_ADVISORY",
                slot = CtorSlot.UMA_MEMORY,
                vendorPackId = packId,
                title = "Compact Memory Ledger",
                description = "Advisory VRAM split for tight memory pressure.",
                priority = 60,
                requires = { _, _ -> true },
                envSet = mapOf(
                    "ENTROPIC_VRAM_MB" to "{{VRAM_MB}}",
                    "ENTROPIC_SHM_MAX_MB" to "{{SHM_MAX_MB}}",
                    "MESA_SHADER_CACHE_MAX_SIZE" to "128M",
                    "ENTROPIC_PERF_CORES" to "{{PERF_CORES}}"
                ),
                weightPoints = 5,
                realizationRatio = 0.75
            )
        )

        CtorSlot.SHADER_FRONTEND -> listOf(
            CtorRecipe(
                id = "ICD_LLVMPIPE_CPU",
                slot = CtorSlot.SHADER_FRONTEND,
                vendorPackId = packId,
                title = "LLVMpipe CPU Rasterizer (Safe 2D)",
                description = "Distro-native Mesa software rasterizer, fully isolated from GPU vaults.",
                priority = 10,
                requires = { _, _ -> true },
                provides = setOf(CapToken.ICD_SOFTWARE_ONLY),
                envSet = mapOf(
                    "LIBGL_ALWAYS_SOFTWARE" to "1",
                    "GALLIUM_DRIVER" to "llvmpipe",
                    "GSK_RENDERER" to "cairo",
                    "QT_QUICK_BACKEND" to "software",
                    "LP_NUM_THREADS" to "{{LP_THREADS}}"
                ),
                envUnset = setOf(
                    "LD_LIBRARY_PATH", "LIBGL_DRIVERS_PATH", "__EGL_VENDOR_LIBRARY_DIRS",
                    "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_LAYER_PATH", "ENABLE_ENTROPIC_VRAM",
                    "MESA_LOADER_DRIVER_OVERRIDE", "TU_DEBUG", "FD_DEV_FEATURES", "ZINK_DESCRIPTORS"
                ),
                probeKernel = ProbeKernelId.K1_SHADER_CORE,
                requireHwRendererName = false,
                weightPoints = 20,
                realizationRatio = 0.25,
                mapsToGpuPipe = GpuPipe.SOFTWARE
            )
        )

        CtorSlot.TILE_BINNING -> listOf(
            CtorRecipe(
                id = "BINNING_BYPASS_SW",
                slot = CtorSlot.TILE_BINNING,
                vendorPackId = packId,
                title = "CPU Scanline Bypass",
                description = "No hardware GMEM tile SRAM required.",
                priority = 10,
                requires = { _, caps -> CapToken.ICD_SOFTWARE_ONLY in caps },
                provides = setOf(CapToken.BINNING_VERIFIED),
                weightPoints = 10,
                realizationRatio = 0.20
            )
        )

        CtorSlot.COMPRESSION_TILING -> listOf(
            CtorRecipe(
                id = "COMPRESSION_LINEAR_SW",
                slot = CtorSlot.COMPRESSION_TILING,
                vendorPackId = packId,
                title = "Linear CPU Framebuffer",
                description = "Uncompressed linear scanlines for Safe 2D.",
                priority = 10,
                requires = { _, caps -> CapToken.ICD_SOFTWARE_ONLY in caps },
                provides = setOf(CapToken.COMPRESSION_VERIFIED),
                weightPoints = 10,
                realizationRatio = 0.20
            )
        )

        CtorSlot.GL_TRANSLATOR -> listOf(
            CtorRecipe(
                id = "GL_SWRAST_FLOOR",
                slot = CtorSlot.GL_TRANSLATOR,
                vendorPackId = packId,
                title = "Mesa swrast CPU GL",
                description = "System Mesa OpenGL fallback (zero vault bleed).",
                priority = 10,
                requires = { _, caps -> CapToken.ICD_SOFTWARE_ONLY in caps },
                provides = setOf(CapToken.GL_TRANSLATOR_SW),
                weightPoints = 15,
                realizationRatio = 0.25
            )
        )

        CtorSlot.WSI_PRESENT -> listOf(
            CtorRecipe(
                id = "WSI_WAYLAND_DMABUF_HWC",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "Native Wayland (DMA-BUF) + HWC DPU Cursor",
                description = "Guest entropic-wl-presentd stacking compositor -> Host Vulkan PKT_DMABUF_COMMIT + cursor_sc.",
                priority = 110,
                requires = { v, caps ->
                    CapToken.GL_TRANSLATOR_HW in caps && v.hasHwcEngine &&
                        v.requestedDriverWire == DisplayDriver.WAYLAND_DMABUF.wireValue
                },
                provides = setOf(CapToken.WSI_DMABUF_VERIFIED),
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.WAYLAND_DMABUF.wireValue,
                    "ENTROPIC_SAFE_GRAPHICS" to "0",
                    "XDG_RUNTIME_DIR" to "/tmp/entropic",
                    "WAYLAND_DISPLAY" to "wayland-0",
                    "XDG_SESSION_TYPE" to "wayland",
                    "GDK_BACKEND" to "wayland,x11",
                    "QT_QPA_PLATFORM" to "wayland;xcb",
                    "SDL_VIDEODRIVER" to "wayland,x11"
                ),
                envUnset = setOf("LIBGL_DRI3_DISABLE", "MESA_VK_WSI_DEBUG", "QT_XCB_GL_INTEGRATION"),
                probeKernel = ProbeKernelId.K1_SHADER_CORE,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 1.0,
                mapsToDisplayDriver = DisplayDriver.WAYLAND_DMABUF
            ),
            CtorRecipe(
                id = "WSI_WAYLAND_SHM_HWC",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "Native Wayland (SHM) + HWC DPU Cursor",
                description = "Guest entropic-wl-presentd stacking compositor -> 8-tile NEON AHardwareBuffer + cursor_sc.",
                priority = 105,
                requires = { v, caps ->
                    CapToken.GL_TRANSLATOR_HW in caps && v.hasHwcEngine &&
                        v.requestedDriverWire == DisplayDriver.WAYLAND_SHM.wireValue
                },
                provides = setOf(CapToken.WSI_WAYLAND_SHM_VERIFIED),
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.WAYLAND_SHM.wireValue,
                    "ENTROPIC_SAFE_GRAPHICS" to "0",
                    "XDG_RUNTIME_DIR" to "/tmp/entropic",
                    "WAYLAND_DISPLAY" to "wayland-0",
                    "XDG_SESSION_TYPE" to "wayland",
                    "GDK_BACKEND" to "wayland,x11",
                    "QT_QPA_PLATFORM" to "wayland;xcb",
                    "SDL_VIDEODRIVER" to "wayland,x11",
                    "MESA_VK_WSI_DEBUG" to "sw"
                ),
                envUnset = setOf("LIBGL_DRI3_DISABLE", "QT_XCB_GL_INTEGRATION"),
                probeKernel = ProbeKernelId.K1_SHADER_CORE,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 0.94,
                mapsToDisplayDriver = DisplayDriver.WAYLAND_SHM
            ),
            CtorRecipe(
                id = "WSI_X11_EGL_PROXY_PBO",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "X11 HWC + libEGL_entropic PBO->XShm",
                description = "Verified glvnd EGL Vendor Proxy presenting hardware GPU directly onto ASurfaceControl + DPU cursor.",
                priority = 100,
                requires = { v, caps ->
                    CapToken.GL_TRANSLATOR_HW in caps && v.hasHwcEngine &&
                        v.requestedDriverWire != DisplayDriver.X11_SW_HWC.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WEBVIEW_FLOOR.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WAYLAND_SHM.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WAYLAND_DMABUF.wireValue
                },
                provides = setOf(CapToken.WSI_X11_VERIFIED),
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.X11_ZINK_HWC.wireValue,
                    "ENTROPIC_SAFE_GRAPHICS" to "0",
                    "LIBGL_DRI3_DISABLE" to "1",
                    "MESA_VK_WSI_DEBUG" to "sw",
                    "QT_XCB_GL_INTEGRATION" to "xcb_egl"
                ),
                probeKernel = ProbeKernelId.K5_WSI_PIXEL,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 0.92,
                mapsToDisplayDriver = DisplayDriver.X11_ZINK_HWC
            ),
            CtorRecipe(
                id = "WSI_X11_EGL_PROXY_SYNC",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "X11 HWC + libEGL_entropic Sync Readback",
                description = "Bypasses PBO DMA via direct scratch readback if PBO map faults.",
                priority = 82,
                requires = { v, caps ->
                    CapToken.GL_TRANSLATOR_HW in caps && v.hasHwcEngine &&
                        v.requestedDriverWire != DisplayDriver.X11_SW_HWC.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WEBVIEW_FLOOR.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WAYLAND_SHM.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WAYLAND_DMABUF.wireValue
                },
                provides = setOf(CapToken.WSI_X11_VERIFIED),
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.X11_ZINK_HWC.wireValue,
                    "ENTROPIC_SAFE_GRAPHICS" to "0",
                    "LIBGL_DRI3_DISABLE" to "1",
                    "MESA_VK_WSI_DEBUG" to "sw",
                    "ENTROPIC_EGL_SYNC_READBACK" to "1",
                    "QT_XCB_GL_INTEGRATION" to "xcb_egl"
                ),
                gloveboxGlobalMask = GloveboxBits.SYNC_READBACK,
                probeKernel = ProbeKernelId.K5_WSI_PIXEL,
                requireHwRendererName = true,
                weightPoints = 15,
                realizationRatio = 0.80,
                mapsToDisplayDriver = DisplayDriver.X11_ZINK_HWC
            ),
            CtorRecipe(
                id = "WSI_WAYLAND_SHM_SW",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "Native Wayland (SHM Software Floor)",
                description = "Vault-isolated software 2D over entropic-wl-presentd + ASurfaceControl + DPU cursor.",
                priority = 42,
                requires = { v, caps ->
                    v.hasHwcEngine && CapToken.ICD_SOFTWARE_ONLY in caps &&
                        (v.requestedDriverWire == DisplayDriver.WAYLAND_SHM.wireValue ||
                            v.requestedDriverWire == DisplayDriver.WAYLAND_DMABUF.wireValue)
                },
                provides = setOf(CapToken.WSI_WAYLAND_SHM_VERIFIED),
                conflictsWith = ConduitRecipeRegistry.HW_GPU_RECIPE_IDS,
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.WAYLAND_SHM.wireValue,
                    "ENTROPIC_SAFE_GRAPHICS" to "1",
                    "XDG_RUNTIME_DIR" to "/tmp/entropic",
                    "WAYLAND_DISPLAY" to "wayland-0",
                    "XDG_SESSION_TYPE" to "wayland",
                    "GDK_BACKEND" to "wayland,x11",
                    "QT_QPA_PLATFORM" to "wayland;xcb",
                    "SDL_VIDEODRIVER" to "wayland,x11",
                    "LIBGL_ALWAYS_SOFTWARE" to "1",
                    "GALLIUM_DRIVER" to "llvmpipe",
                    "GSK_RENDERER" to "cairo",
                    "QT_QUICK_BACKEND" to "software"
                ),
                envUnset = setOf(
                    "LD_LIBRARY_PATH", "LIBGL_DRIVERS_PATH", "__EGL_VENDOR_LIBRARY_DIRS",
                    "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_LAYER_PATH", "ENABLE_ENTROPIC_VRAM",
                    "MESA_LOADER_DRIVER_OVERRIDE", "TU_DEBUG", "FD_DEV_FEATURES", "ZINK_DESCRIPTORS",
                    "LIBGL_DRI3_DISABLE", "QT_XCB_GL_INTEGRATION"
                ),
                probeKernel = ProbeKernelId.K5_WSI_PIXEL,
                requireHwRendererName = false,
                weightPoints = 15,
                realizationRatio = 0.50,
                mapsToDisplayDriver = DisplayDriver.WAYLAND_SHM
            ),
            CtorRecipe(
                id = "WSI_X11_SAFE_2D",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "X11 Safe 2D + HWC (Vault-Isolated Floor)",
                description = "Strict software 2D over ASurfaceControl + DPU cursor; zero GPU vault contamination.",
                priority = 40,
                requires = { v, caps ->
                    v.hasHwcEngine && CapToken.ICD_SOFTWARE_ONLY in caps &&
                        v.requestedDriverWire != DisplayDriver.WEBVIEW_FLOOR.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WAYLAND_SHM.wireValue &&
                        v.requestedDriverWire != DisplayDriver.WAYLAND_DMABUF.wireValue
                },
                provides = setOf(CapToken.WSI_X11_VERIFIED),
                conflictsWith = ConduitRecipeRegistry.HW_GPU_RECIPE_IDS,
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.X11_SW_HWC.wireValue,
                    "ENTROPIC_SAFE_GRAPHICS" to "1",
                    "LIBGL_ALWAYS_SOFTWARE" to "1",
                    "GALLIUM_DRIVER" to "llvmpipe",
                    "GSK_RENDERER" to "cairo",
                    "QT_QUICK_BACKEND" to "software"
                ),
                envUnset = setOf(
                    "LD_LIBRARY_PATH", "LIBGL_DRIVERS_PATH", "__EGL_VENDOR_LIBRARY_DIRS",
                    "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_LAYER_PATH", "ENABLE_ENTROPIC_VRAM",
                    "MESA_LOADER_DRIVER_OVERRIDE", "TU_DEBUG", "FD_DEV_FEATURES", "ZINK_DESCRIPTORS",
                    "QT_XCB_GL_INTEGRATION"
                ),
                probeKernel = ProbeKernelId.K5_WSI_PIXEL,
                requireHwRendererName = false,
                weightPoints = 15,
                realizationRatio = 0.45,
                mapsToDisplayDriver = DisplayDriver.X11_SW_HWC
            ),
            CtorRecipe(
                id = "WSI_WEBVIEW_TOKEN_PTY",
                slot = CtorSlot.WSI_PRESENT,
                vendorPackId = packId,
                title = "Hardware WebView Floor (Zero-X11)",
                description = "Headless Chromium Hardware-Skia WebView console floor.",
                priority = 15,
                requires = { v, _ ->
                    v.requestedDriverWire == DisplayDriver.WEBVIEW_FLOOR.wireValue || !v.hasHwcEngine
                },
                provides = setOf(CapToken.WSI_WEBVIEW_ONLY),
                conflictsWith = ConduitRecipeRegistry.HW_GPU_RECIPE_IDS,
                envSet = mapOf(
                    "ENTROPIC_DISPLAY_DRIVER" to DisplayDriver.WEBVIEW_FLOOR.wireValue,
                    "ENTROPIC_LAUNCH_MODE" to "headless_web",
                    "ENTROPIC_SAFE_GRAPHICS" to "1"
                ),
                weightPoints = 15,
                realizationRatio = 0.25,
                mapsToDisplayDriver = DisplayDriver.WEBVIEW_FLOOR
            )
        )

        CtorSlot.MEDIA_DSP -> listOf(
            CtorRecipe(
                id = "MEDIA_TERMUXVA_INLINE",
                slot = CtorSlot.MEDIA_DSP,
                vendorPackId = packId,
                title = "MediaCodec Video DSP (Inline Safe)",
                description = "Hardware H.264/HEVC decode/encode decoupled from GPU driver.",
                priority = 80,
                requires = { v, _ -> v.hasHwVideoCodecs && v.hasTermuxVa },
                provides = setOf(CapToken.MEDIA_HW_READY),
                envSet = mapOf("ENTROPIC_VAAPI_ENABLE" to "1", "TERMUX_VA_GPU_BACKEND" to "inline"),
                weightPoints = 10,
                realizationRatio = 0.90
            ),
            CtorRecipe(
                id = "MEDIA_CPU_FALLBACK",
                slot = CtorSlot.MEDIA_DSP,
                vendorPackId = packId,
                title = "CPU FFmpeg Media Decode",
                description = "Software video decode when MediaCodec bridge unavailable.",
                priority = 10,
                requires = { _, _ -> true },
                envSet = mapOf("ENTROPIC_VAAPI_ENABLE" to "0"),
                weightPoints = 10,
                realizationRatio = 0.30
            )
        )

        CtorSlot.AUDIO_STREAM -> listOf(
            CtorRecipe(
                id = "AUDIO_BLOCKING_48K_VSYNC",
                slot = CtorSlot.AUDIO_STREAM,
                vendorPackId = packId,
                title = "48kHz Hardware-Clocked ALSA + VSync Pacer",
                description = "Blocking AudioTrack S16_LE/48kHz synced with native {{TARGET_HZ}}Hz HWC.",
                priority = 100,
                requires = { _, _ -> true },
                provides = setOf(CapToken.AUDIO_48K_READY),
                envSet = mapOf(
                    "SDL_AUDIODRIVER" to "alsa",
                    "AUDIODEV" to "default",
                    "PULSE_AUTOSPAWN" to "0",
                    "PIPEWIRE_RUNTIME_DIR" to "/nonexistent",
                    "ENTROPIC_TARGET_FPS" to "{{TARGET_HZ}}"
                ),
                weightPoints = 5,
                realizationRatio = 1.0
            )
        )
    }
}
