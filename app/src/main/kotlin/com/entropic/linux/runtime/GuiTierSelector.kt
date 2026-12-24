package com.entropic.linux.runtime

import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GuiTier

data class GuiEligibilityReport(
    val fatClassAEligible: Boolean,
    val fatClassBEligible: Boolean,
    val shouldPromptUser: Boolean,
    val recommendedTier: GuiTier,
    val effectiveFatClass: String, // "B", "A", or "none"
    val defaultFatVramMb: Int,
    val defaultThinVramMb: Int,
    val hardwareBadge: String,
    val autoThinReason: String
)

/**
 * Deterministic Pre-Deploy Hardware Gate for Fat GUI (beautified) vs Thin GUI (fast floor).
 *
 * - If hardware fails the Fat Class A floor (or distro is Thin-only) -> silently defaults to Thin.
 * - If hardware passes Class A -> prompts user (Fat vs Thin + VRAM rung).
 * - If device passes Class A but fails Class B (e.g. 5.2 GB phone) -> pins Fat to Class A
 *   (identical wallpapers/themes/Wingpanel/Plank on xfwm4/marco, zero KMS compositor crashes).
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

        if (!distro.supportsFatGui || distro.fatGuiClass.equals("none", ignoreCase = true)) {
            return GuiEligibilityReport(
                fatClassAEligible = false,
                fatClassBEligible = false,
                shouldPromptUser = false,
                recommendedTier = GuiTier.THIN,
                effectiveFatClass = "none",
                defaultFatVramMb = 256,
                defaultThinVramMb = minOf(256, maxVram),
                hardwareBadge = hwBadge,
                autoThinReason = "${distro.displayName} is optimized for Thin GUI."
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

        val defThinVram = when {
            totalRamMb >= 10_500 -> minOf(512, maxVram)
            totalRamMb >= 5_500 -> minOf(256, maxVram)
            else -> minOf(128, maxVram)
        }

        return GuiEligibilityReport(
            fatClassAEligible = classAOk,
            fatClassBEligible = classBOk,
            shouldPromptUser = classAOk,
            recommendedTier = if (classAOk) GuiTier.FAT else GuiTier.THIN,
            effectiveFatClass = effectiveClass,
            defaultFatVramMb = defFatVram,
            defaultThinVramMb = defThinVram,
            hardwareBadge = hwBadge,
            autoThinReason = if (classAOk) "" else "Auto-selected Thin GUI: ${reasons.joinToString("; ")}."
        )
    }
}
