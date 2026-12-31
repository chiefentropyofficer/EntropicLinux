package com.entropic.linux.runtime

import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GuiTier

data class GuiEligibilityReport(
    val entropicEligible: Boolean = true,
    val fatClassAEligible: Boolean,
    val fatClassBEligible: Boolean,
    val shouldPromptUser: Boolean,
    val recommendedTier: GuiTier,
    val effectiveFatClass: String, // "B", "A", or "none"
    val defaultEntropicVramMb: Int,
    val defaultFatVramMb: Int,
    val defaultThinVramMb: Int,
    val hardwareBadge: String,
    val autoThinReason: String
)

/**
 * Deterministic Pre-Deploy Hardware Gate for Entropic GUI (default DATUM Pantheon over Thin base),
 * Thin GUI (fast lightweight DE), and Fat GUI (full native distro desktop).
 *
 * - All 18 distros default to [GuiTier.ENTROPIC] (Thin base DE + DATUM Pantheon Wayland shell
 *   with instant offline fallback to DATUM-skinned Thin X11).
 * - Users can override to [GuiTier.THIN] on any device or [GuiTier.FAT] when hardware passes
 *   Class A/B floors.
 */
object GuiTierSelector {

    fun evaluate(
        caps: DeviceCaps,
        distro: DistroDefinition
    ): GuiEligibilityReport {
        val totalRamMb = (caps.totalRamBytes / (1024L * 1024L)).toInt()
        val availRamMb = (caps.availRamBytes / (1024L * 1024L)).toInt()
        val freeGb = caps.freeStorageBytes / (1024.0 * 1024.0 * 1024.0)
        val hasHwGpu = (caps.kgslRw || caps.maliRw) && caps.hasVulkan11
        val maxVram = VramBudgetPolicy.computeMaxSafeVramMb(caps)

        val gpuLabel = when {
            caps.kgslRw && caps.hasVulkan11 -> "Adreno Vulkan"
            caps.maliRw && caps.hasVulkan11 -> "Mali Vulkan"
            caps.hasVulkan11 -> "Host Vulkan"
            else -> "Software 2D"
        }
        val hwBadge = "%.1f GB RAM • %s • %.1f GB Free • Max VRAM %d MB".format(
            totalRamMb / 1024.0, gpuLabel, freeGb, maxVram
        )

        val defThinVram = when {
            totalRamMb >= 10_500 -> minOf(512, maxVram)
            totalRamMb >= 5_500 -> minOf(256, maxVram)
            else -> minOf(128, maxVram)
        }
        val defEntropicVram = when {
            totalRamMb >= 10_500 -> minOf(1024, maxVram)
            totalRamMb >= 4_800 -> minOf(512, maxVram)
            else -> minOf(256, maxVram)
        }.coerceAtLeast(minOf(128, maxVram))

        if (!distro.supportsFatGui || distro.fatGuiClass.equals("none", ignoreCase = true)) {
            return GuiEligibilityReport(
                entropicEligible = true,
                fatClassAEligible = false,
                fatClassBEligible = false,
                shouldPromptUser = true,
                recommendedTier = GuiTier.ENTROPIC,
                effectiveFatClass = "none",
                defaultEntropicVramMb = defEntropicVram,
                defaultFatVramMb = 256,
                defaultThinVramMb = defThinVram,
                hardwareBadge = hwBadge,
                autoThinReason = "${distro.displayName} does not support Fat GUI; Entropic GUI (default) or Thin GUI available."
            )
        }

        val reqFatDiskGb = maxOf(distro.estFatDiskGb.toDouble(), 4.5)
        val reasons = mutableListOf<String>()
        if (!caps.canRunGui) reasons += "device graphics below GUI floor"
        if (totalRamMb < 3800) reasons += "total RAM %.1f GB < 4.0 GB floor".format(totalRamMb / 1024.0)
        if (availRamMb < 1100) reasons += "free RAM %d MB < 1100 MB floor".format(availRamMb)
        if (freeGb < reqFatDiskGb) reasons += "free storage %.1f GB < %.1f GB needed for Fat GUI".format(freeGb, reqFatDiskGb)
        if (caps.totalCpuCount < 4) reasons += "CPU cores ${caps.totalCpuCount} < 4"
        if (maxVram < 256) reasons += "safe VRAM ceiling ${maxVram} MB < 256 MB"

        val classAOk = reasons.isEmpty()
        val classBOk = classAOk &&
            distro.fatGuiClass.equals("B", ignoreCase = true) &&
            totalRamMb >= 5800 &&
            availRamMb >= 1900 &&
            freeGb >= maxOf(reqFatDiskGb + 1.5, 7.5) &&
            hasHwGpu &&
            caps.perfCoreCount >= 2 &&
            maxVram >= 512

        val effectiveClass = when {
            classBOk -> "B"
            classAOk -> "A"
            else -> "none"
        }

        val defFatVram = when {
            classBOk && totalRamMb >= 10_500 -> minOf(2048, maxVram)
            classBOk -> minOf(1024, maxVram)
            totalRamMb >= 10_500 -> minOf(1024, maxVram)
            else -> minOf(512, maxVram)
        }.coerceAtLeast(minOf(256, maxVram))

        return GuiEligibilityReport(
            entropicEligible = true,
            fatClassAEligible = classAOk,
            fatClassBEligible = classBOk,
            shouldPromptUser = true,
            recommendedTier = GuiTier.ENTROPIC,
            effectiveFatClass = effectiveClass,
            defaultEntropicVramMb = defEntropicVram,
            defaultFatVramMb = defFatVram,
            defaultThinVramMb = defThinVram,
            hardwareBadge = hwBadge,
            autoThinReason = if (classAOk) "" else "Fat GUI unavailable (${reasons.joinToString("; ")}); using Entropic GUI (default)."
        )
    }
}
