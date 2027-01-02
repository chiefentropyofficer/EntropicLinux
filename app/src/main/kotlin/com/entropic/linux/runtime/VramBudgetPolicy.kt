package com.entropic.linux.runtime

import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.GuiTier
import kotlin.math.floor

data class VramAllocationPlan(
    val resolvedVramMb: Int,
    val algorithmicDefaultMb: Int,
    val maxSafeVramMb: Int,
    val guiFloorMb: Int,
    val splitSystemRamMb: Int,
    val summary: String
)

/**
 * Hardware-adaptive, crash-bounded UMA Graphics Memory (VRAM) Budget Policy.
 *
 * Computes discrete rungs (64 -> 4096 MB) capped safely below Android LMKD thresholds:
 *   Honor 200 (12 GB, Adreno 720) -> unlocks up to 4096 MB
 *   SM-A276B (5.2 GB, Adreno 710) -> capped safely at 1024 MB
 *   4 GB entry device             -> capped safely at 512 MB
 */
object VramBudgetPolicy {

    val RUNGS_MB: List<Int> = listOf(64, 128, 256, 512, 1024, 2048, 3072, 4096)

    fun computeMaxSafeVramMb(caps: DeviceCaps): Int {
        val totalMb = (caps.totalRamBytes / (1024L * 1024L)).toInt().coerceAtLeast(1024)
        val availMb = (caps.availRamBytes / (1024L * 1024L)).toInt().coerceAtLeast(512)
        val byTotal = floor(totalMb * 0.35).toInt()
        val byAvail = (availMb - 1280).coerceAtLeast(256)
        // On high-RAM devices (10 GB+), allow up to 35% of total RAM even if Android caches occupy availMem
        // Otherwise the cap must honor BOTH total and current available RAM (floor 512 MB), so a
        // memory-pressured 4 GB device resolves to 512 MB — as documented — instead of 1024 MB.
        val rawCap = if (totalMb >= 10_000) byTotal else minOf(byTotal, maxOf(byAvail, 512))
        return snapDownToRung(rawCap.coerceIn(64, 4096))
    }

    fun computeGuiFloorMb(distro: DistroDefinition?, guiTier: GuiTier, wmSafe: Boolean): Int = when (guiTier) {
        GuiTier.ENTROPIC -> 128
        GuiTier.THIN -> 64
        GuiTier.FAT -> {
            if (distro?.supportsFatGui != true) {
                64
            } else {
                val effectiveClass = if (wmSafe) "A" else distro.fatGuiClass.uppercase()
                when (effectiveClass) {
                    "B" -> 512
                    "A" -> 256
                    else -> 64
                }
            }
        }
    }

    fun resolvePlan(
        caps: DeviceCaps,
        distro: DistroDefinition?,
        cfg: DistroRuntimeConfig,
        activePipe: GpuPipe,
        activeDriver: DisplayDriver
    ): VramAllocationPlan {
        val totalMb = (caps.totalRamBytes / (1024L * 1024L)).toInt().coerceAtLeast(2048)
        val maxSafe = computeMaxSafeVramMb(caps)
        val guiFloor = computeGuiFloorMb(distro, cfg.guiTier, cfg.guiWmSafe).coerceAtMost(maxSafe)

        val baseByTierAndRam = when {
            cfg.guiTier == GuiTier.FAT && !cfg.guiWmSafe && distro?.fatGuiClass.equals("B", ignoreCase = true) -> when {
                totalMb >= 10_500 -> 2048
                totalMb >= 7_000 -> 1024
                else -> 512
            }
            cfg.guiTier == GuiTier.FAT -> when {
                totalMb >= 10_500 -> 2048
                totalMb >= 4_800 -> 512
                else -> 256
            }
            cfg.guiTier == GuiTier.ENTROPIC -> when {
                totalMb >= 10_500 -> 1024
                totalMb >= 4_800 -> 512
                else -> 256
            }
            else -> when {
                totalMb >= 10_500 -> 1024
                totalMb >= 4_800 -> 512
                else -> 256
            }
        }

        // Silicon & display lane multiplier so software/WebView never starve CPU RAM
        val laneMult = when {
            activeDriver == DisplayDriver.WEBVIEW_FLOOR -> 0.50
            activePipe == GpuPipe.SOFTWARE -> 0.50
            activePipe == GpuPipe.VIRGL || activePipe == GpuPipe.VENUS_ZINK -> 0.75
            else -> 1.0
        }

        val algoDefault = snapDownToRung((baseByTierAndRam * laneMult).toInt().coerceIn(guiFloor, maxSafe))
        val requested = cfg.vramBudgetMb
        val resolved = if (requested <= 0) {
            algoDefault
        } else {
            snapNearestAllowed(requested, guiFloor, maxSafe)
        }

        // Split UMA topology for synthetic /proc/meminfo & sysinfo() so Linux doesn't double-count LPDDR
        val safeHostUsable = floor(totalMb * 0.85).toInt().coerceAtLeast(1024)
        val splitSysRam = (safeHostUsable - resolved).coerceAtLeast(1024)

        val modeTag = if (requested <= 0) "Auto" else "Manual"
        val summary = "$modeTag ${resolved}MB VRAM (Max safe ${maxSafe}MB • Split RAM ${splitSysRam}MB)"
        return VramAllocationPlan(
            resolvedVramMb = resolved,
            algorithmicDefaultMb = algoDefault,
            maxSafeVramMb = maxSafe,
            guiFloorMb = guiFloor,
            splitSystemRamMb = splitSysRam,
            summary = summary
        )
    }

    fun stepDownOneRung(currentMb: Int): Int {
        val idx = RUNGS_MB.indexOfFirst { it >= currentMb }
        // R14 (audit M-12/KB-6): out-of-range input wrapped to the SMALLEST rung (a 64x
        // step-down); clamp to the largest instead. Unreachable today (all producers
        // snap into range) — this is the defensive direction any future caller needs.
        return when {
            idx < 0 -> RUNGS_MB.last()
            idx == 0 -> RUNGS_MB.first()
            else -> RUNGS_MB[idx - 1]
        }
    }

    private fun snapDownToRung(mb: Int): Int =
        RUNGS_MB.lastOrNull { it <= mb } ?: RUNGS_MB.first()

    private fun snapNearestAllowed(mb: Int, minMb: Int, maxMb: Int): Int {
        val clamped = mb.coerceIn(minMb, maxMb)
        return RUNGS_MB.filter { it in minMb..maxMb }
            .minByOrNull { kotlin.math.abs(it - clamped) }
            ?: snapDownToRung(maxMb)
    }
}
