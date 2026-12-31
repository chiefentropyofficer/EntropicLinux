package com.entropic.linux.data

import androidx.annotation.DrawableRes

enum class DistroTier(val wireValue: String) {
    CORE("core"),
    EXPANDABLE("expandable");

    companion object {
        fun fromWire(value: String?): DistroTier =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: EXPANDABLE
    }
}

/**
 * Capability tier (registry schema 4): the honest, ARM64-binary-reality-driven catalog tier.
 * Drives UI ordering, the Settings experimental gate (LIGHTWEIGHT/SPECIALIZED stay gated) and
 * the GPU-vault deploy gate. Lower [rank] sorts first.
 */
enum class CapabilityTier(val wireValue: String, val displayLabel: String, val rank: Int) {
    CORE("core", "Core Workstation", 0),
    EXTENDED("extended", "Extended Workstation", 1),
    LIGHTWEIGHT("lightweight", "Software-Only Desktop", 2),
    SPECIALIZED("specialized", "Specialized / Toolchain", 3);

    companion object {
        fun fromWire(value: String?): CapabilityTier =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: EXTENDED
    }
}

enum class DesktopFlavor(val wireValue: String, val displayLabel: String) {
    XFCE("xfce", "XFCE Desktop"),
    LXQT("lxqt", "Light Desktop (LXQt)"),
    MATE("mate", "MATE Desktop");

    companion object {
        fun fromWire(value: String?): DesktopFlavor =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: XFCE
    }
}

enum class RuntimeEngine(val wireValue: String, val displayLabel: String) {
    UPROOT("uproot", "Fast Engine (uProot)"),
    PROOT("proot", "Standard Engine (PRoot)");

    companion object {
        fun fromWire(value: String?): RuntimeEngine =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: PROOT
    }
}

enum class LaunchMode(val wireValue: String, val displayLabel: String) {
    DESKTOP("desktop", "Full Desktop"),
    HEADLESS_WEB("headless_web", "Browser Mode"),
    OFFLOAD("offload", "Remote Link");

    companion object {
        fun fromWire(value: String?): LaunchMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: DESKTOP
    }
}

enum class DisplayDriver(val wireValue: String, val displayLabel: String, val isWayland: Boolean) {
    AUTO("auto", "Auto (Staging Probe)", false),
    WAYLAND_DMABUF("wayland_dmabuf", "Native Wayland (DMA-BUF)", true),
    WAYLAND_SHM("wayland_shm", "Native Wayland (SHM)", true),
    X11_ZINK_HWC("x11_zink_hwc", "X11 Turnip/Zink + HWC", false),
    X11_SW_HWC("x11_sw_hwc", "X11 Safe 2D + HWC", false),
    WEBVIEW_FLOOR("webview_floor", "Hardware WebView Floor", false);

    companion object {
        fun fromWire(value: String?): DisplayDriver =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: AUTO

        fun demoteOneRung(current: DisplayDriver): DisplayDriver = when (current) {
            WAYLAND_DMABUF -> WAYLAND_SHM
            WAYLAND_SHM -> X11_ZINK_HWC
            X11_ZINK_HWC -> X11_SW_HWC
            X11_SW_HWC -> WEBVIEW_FLOOR
            WEBVIEW_FLOOR, AUTO -> X11_SW_HWC
        }
    }
}

enum class GpuPipe(
    val wireValue: String,
    val displayLabel: String,
    val technicalName: String,
    val priorityRung: Int,
    val vaultId: String?,
    val requiresVirglDaemon: Boolean
) {
    TURNIP_ZINK("turnip_zink", "Adreno Vulkan + Zink", "Turnip Vulkan + Zink (KGSL)", 1, "kgsl", false),
    FREEDRENO("freedreno", "Adreno Direct GL", "Freedreno GL (KGSL)", 2, "kgsl", false),
    PANVK_ZINK("panvk_zink", "Mali Vulkan Graphics", "PanVK + Zink (Mali)", 3, "panvk", false),
    VENUS_ZINK("venus_zink", "Universal Vulkan Bridge", "Venus + Zink (vtest)", 4, null, true),
    VIRGL("virgl", "Universal 3D Bridge", "VirGL virpipe (vtest)", 5, null, true),
    SOFTWARE("software", "Compatibility 2D Mode", "Software Floor (llvmpipe)", 6, null, false);

    companion object {
        fun fromWire(value: String?): GpuPipe {
            if (value.isNullOrBlank()) return TURNIP_ZINK
            if (value.equals("turnip_gmem", ignoreCase = true)) return TURNIP_ZINK
            return entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: SOFTWARE
        }

        val orderedByPriority: List<GpuPipe>
            get() = entries.sortedBy { it.priorityRung }
    }
}

typealias GpuBackend = GpuPipe

enum class MountTargetRoot(val wire: String, val guestBase: String, val displayLabel: String) {
    HOME("home", "/home/entropic", "Home (/home/entropic)"),
    MNT("mnt", "/mnt", "System (/mnt)");

    companion object {
        fun fromWire(v: String?): MountTargetRoot =
            entries.firstOrNull { it.wire.equals(v, ignoreCase = true) } ?: MNT
    }
}

data class FolderMountRule(
    val hostPath: String,
    val targetRoot: MountTargetRoot = MountTargetRoot.MNT,
    val mountName: String
) {
    fun safeMountName(): String {
        val cleaned = mountName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trimStart('.')
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "shared" else cleaned
    }

    fun guestPath(): String = "${targetRoot.guestBase}/${safeMountName()}"
}

enum class GuiTier(val wireValue: String, val displayLabel: String, val shortBadge: String) {
    ENTROPIC("entropic", "Entropic Datum", "Entropic Datum"),
    THIN("thin", "Thin GUI (Fast Lightweight)", "Thin GUI"),
    FAT("fat", "Fat GUI (Beautified Full Desktop)", "Fat GUI");

    companion object {
        fun fromWire(value: String?): GuiTier =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: ENTROPIC
    }
}

enum class VramEnforcement(val wireValue: String, val displayLabel: String) {
    STRICT("strict", "Strict Hardware Wall (Vulkan + Host Gate)"),
    ADVISORY("advisory", "Advisory Budget (Host Gate + UMA Split)");

    companion object {
        fun fromWire(value: String?): VramEnforcement =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: STRICT
    }
}

data class DistroDefinition(
    val id: String,
    val displayName: String,
    val tier: DistroTier,
    val lxcProductKey: String,
    val mesaAbiKey: String,
    val defaultDe: DesktopFlavor,
    val aliasClass: String,
    val summary: String,
    @DrawableRes val iconResId: Int,
    val directRootfsUrl: String? = null,
    val directRootfsSha256: String? = null,
    val directMesaUrl: String? = null,
    val directMesaSha256: String? = null,
    val directPanvkUrl: String? = null,
    val directPanvkSha256: String? = null,
    val pkgManager: String = "apt",
    val libc: String = "glibc",
    val stabilityTier: String = "guaranteed",
    val initSystem: String = "systemd",
    val distroFamily: String = "debian",
    val supportsFatGui: Boolean = true,
    val fatGuiClass: String = "A",
    val fatDeLabel: String = "",
    val waylandReady: Boolean = true,
    val estThinRamMb: Int = 220,
    val estFatRamMb: Int = 460,
    val estFatDiskGb: Float = 5.0f,
    val capabilityTier: CapabilityTier = CapabilityTier.EXTENDED,
    val gpuVaultSupported: Boolean = true,
    val gpuVaultNote: String = "",
    val suiteCapabilities: List<String> = emptyList()
) {
    val isSystemdFree: Boolean
        get() = !initSystem.equals("systemd", ignoreCase = true)

    /** True when this distro sits behind the Settings "extended systems" gate (Tier 2/3). */
    val isExperimentalTier: Boolean
        get() = capabilityTier == CapabilityTier.LIGHTWEIGHT || capabilityTier == CapabilityTier.SPECIALIZED
}

data class DistroRuntimeConfig(
    val distroId: String,
    val isDeployed: Boolean = false,
    val aliasEnabled: Boolean = false,
    val runtimeEngine: RuntimeEngine = RuntimeEngine.PROOT,
    val uprootVerified: Boolean = false,
    val useOverlayUpper: Boolean = true,
    val deFlavor: DesktopFlavor = DesktopFlavor.XFCE,
    val guiTier: GuiTier = GuiTier.ENTROPIC,
    val guiWmSafe: Boolean = true,
    val vramBudgetMb: Int = 0, // 0 = Algorithmic Auto
    val vramEnforcement: VramEnforcement = VramEnforcement.ADVISORY,
    val gpuPipe: GpuPipe = GpuPipe.TURNIP_ZINK,
    val gpuAutoSelect: Boolean = true,
    val latchedPipe: GpuPipe? = null,
    val demotedPipes: Set<GpuPipe> = emptySet(),
    val probeFingerprint: String = "",
    val lastProbeRenderer: String = "",
    val launchMode: LaunchMode = LaunchMode.DESKTOP,
    val displayDriver: DisplayDriver = DisplayDriver.AUTO,
    val latchedDisplayDriver: DisplayDriver? = null,
    val displayDriverSummary: String = "",
    val forceNativeResOnSoftware: Boolean = false,
    val vaapiEnabled: Boolean = true,
    val pinPerfCores: Boolean = true,
    val dri3DisablePresentWaitFence: Boolean = false,
    val vkWsiSoftwarePresent: Boolean = false,
    val prootNoSeccomp: Boolean = false,
    val mesaPinnedTag: String = "latest",
    val installedMesaTag: String = "",
    val installedPanvkTag: String = "",
    val displayWidth: Int = 1920,
    val displayHeight: Int = 1080,
    val displayDpi: Int = 120,
    val displayOrientation: String = "landscape",
    val audioBufferMs: Int = 50,
    val localRootfsPath: String = "",
    val localMesaPath: String = "",
    val localPanvkPath: String = "",
    val lastError: String = "",
    val customLabel: String = "",
    val customIconUrl: String = "",
    val customMounts: List<FolderMountRule> = emptyList()
) {
    val gpuBackend: GpuPipe get() = gpuPipe
}

data class GlobalSettings(
    val customRegistryUrl: String = "",
    val remoteRegistryEtag: String = "",
    val showExpandableDistros: Boolean = false,
    val pendingAliasSync: Boolean = false,
    val childProcessGuardAck: Boolean = false,
    val magicOsBatteryAck: Boolean = false,
    val activeDistroId: String = "devuan_excalibur",
    val onboardingComplete: Boolean = false,
    val saveLogsEnabled: Boolean = false,
    val logFolderUri: String = "",
    val logFolderPath: String = "",
    val hardwareBaselineSummary: String = ""
)

data class ResolvedArtifacts(
    val distroId: String,
    val rootfsUrl: String,
    val rootfsSha256: String?,
    val rootfsIsLocalFile: Boolean,
    val rootfsSourceLabel: String,
    val mesaUrl: String?,
    val mesaTag: String?,
    val mesaAssetName: String?,
    val mesaIsLocalFile: Boolean,
    val mesaSha256: String? = null,
    val turnipUrl: String? = null,
    val turnipTag: String? = null,
    val turnipAssetName: String? = null,
    val turnipSha256: String? = null,
    val panvkUrl: String? = null,
    val panvkTag: String? = null,
    val panvkAssetName: String? = null,
    val panvkIsLocalFile: Boolean = false,
    val panvkSha256: String? = null,
    val resolvedAtEpochMs: Long = System.currentTimeMillis()
)
