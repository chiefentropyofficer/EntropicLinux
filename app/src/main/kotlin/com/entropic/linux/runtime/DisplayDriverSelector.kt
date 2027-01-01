package com.entropic.linux.runtime

import android.content.Context
import android.os.Build
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import java.io.File

data class DisplayDriverScorecard(
    val selected: DisplayDriver,
    val score: Double,
    val hostVkCaps: Int,
    val hasGuestWayland: Boolean,
    val hasGuestXwayland: Boolean,
    val hasGuestXvfb: Boolean,
    val summary: String
)

/**
 * Deterministic 4-stage Deploy-Staging Display Driver Selector.
 *
 * Ranks candidate display stacks (WAYLAND_DMABUF, WAYLAND_SHM, X11_ZINK_HWC, X11_SW_HWC,
 * WEBVIEW_FLOOR) by:
 *   Score(d) = 0.50 * R_stability(d) + 0.35 * S_speed(d) + 0.15 * E_zero_copy(d)
 *
 * S_speed is a per-driver static estimate (NEON vs zink vs software copy cost). R7-P6b
 * removed the old probeMs/speedFactor term: it measured only the probe's own
 * File.exists() nanoseconds (16.6/(probeMs+6) always clamped to 1.0), so it contributed
 * nothing variable to any candidate's speed weight.
 *
 * Hard Reliability Gate:
 *   - Pure Wayland is NEVER auto-selected for X11-only desktop sessions (MATE, XFCE 4.18,
 *     Openbox) unless guest Xwayland is verified present OR the user explicitly chose Wayland.
 *   - Hardware DMA-BUF Wayland requires verified Host Vulkan VK_EXT_external_memory_dma_buf
 *     + VK_ANDROID_external_memory_android_hardware_buffer
 */
object DisplayDriverSelector {

    /**
     * DATUM GUI-only (GuiTier.ENTROPIC) pre-launch X11 vs Wayland assignment.
     *
     * Inspects the live detected GPU pipe, HWC/ASurfaceControl availability, DMA-BUF export,
     * and Elimination Chamber, and returns the working X11 or Wayland backend for the current
     * DATUM session only. Does NOT mutate Display Driver settings or picker state.
     */
    fun selectDatumBackend(
        context: Context,
        distro: DistroDefinition,
        caps: DeviceCaps,
        effectivePipe: GpuPipe,
        onLog: (String) -> Unit = {}
    ): DisplayDriver {
        val hwcLoaded = EntropicHwcNative.ensureLoaded()
        val sealedAd = com.entropic.linux.conduit.ConduitAdapterStore.loadPrimary(context, distro.id)
        val hasHostDmabuf = caps.hasVulkan11 && (sealedAd?.silicon?.dmabufExportOk == true)
        val hasAsurface = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val chamber = com.entropic.linux.conduit.EliminationChamberStore.load(context, distro.id)
        fun chamberAllows(d: DisplayDriver): Boolean = chamber == null || chamber.isDriverSupported(d)

        val useZeroCopyWayland = effectivePipe in setOf(GpuPipe.TURNIP_ZINK, GpuPipe.PANVK_ZINK) &&
            hwcLoaded && hasAsurface && hasHostDmabuf &&
            chamberAllows(DisplayDriver.WAYLAND_DMABUF)
        val useSwWayland = effectivePipe == GpuPipe.SOFTWARE &&
            hwcLoaded && hasAsurface &&
            chamberAllows(DisplayDriver.WAYLAND_SHM)

        val (selected, reason) = when {
            useZeroCopyWayland -> DisplayDriver.WAYLAND_DMABUF to
                "Wayland DMA-BUF zero-copy on ${effectivePipe.wireValue}"
            effectivePipe != GpuPipe.SOFTWARE && chamberAllows(DisplayDriver.X11_ZINK_HWC) ->
                DisplayDriver.X11_ZINK_HWC to
                    "X11 matched to ${effectivePipe.wireValue} (no verified DMA-BUF)"
            useSwWayland -> DisplayDriver.WAYLAND_SHM to
                "Wayland SHM on software pipe"
            chamberAllows(DisplayDriver.X11_SW_HWC) -> DisplayDriver.X11_SW_HWC to
                "X11 software floor"
            else -> DisplayDriver.X11_SW_HWC to "X11 safe fallback"
        }
        onLog("[DATUM:BACKEND] Assigned ${if (selected.isWayland) "Wayland" else "X11"} (${selected.displayLabel}) — $reason (pipe=${effectivePipe.wireValue}, hwc=$hwcLoaded, dmabuf=$hasHostDmabuf)")
        return selected
    }

    fun probeAndSelect(
        context: Context,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        effectivePipe: GpuPipe,
        onLog: (String) -> Unit = {}
    ): DisplayDriverScorecard {
        val hwcLoaded = EntropicHwcNative.ensureLoaded()
        val sealedAd = com.entropic.linux.conduit.ConduitAdapterStore.loadPrimary(context, distro.id)
        val hasHostDmabuf = caps.hasVulkan11 && (sealedAd?.silicon?.dmabufExportOk == true)
        val vkCaps = (if (caps.hasVulkan11) 1 else 0) or (if (hasHostDmabuf) 2 else 0)
        val hasAsurface = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val rootfs = EntropicContracts.distroBaseDir(context, distro.id)
        val hasGuestWayland = hasGuestLibOrBin(rootfs, "libwayland-client.so") ||
            hasGuestLibOrBin(rootfs, "foot") ||
            hasGuestLibOrBin(rootfs, "weston")
        val hasGuestXwayland = hasGuestBin(rootfs, "Xwayland")
        val hasGuestXvfb = hasGuestBin(rootfs, "Xvfb")
        val hasNativeWaylandDe = hasGuestBin(rootfs, "labwc") ||
            hasGuestBin(rootfs, "waybar") ||
            hasGuestBin(rootfs, "sway") ||
            hasGuestBin(rootfs, "foot")

        // R7-P6b: probeMs/speedFactor removed — it timed only the File.exists() checks
        // above (sub-millisecond), so the speed term never varied; S_speed is the
        // per-driver constant below.
        val chamber = com.entropic.linux.conduit.EliminationChamberStore.load(context, distro.id)

        // If user explicitly locked a non-AUTO driver, respect it unless eliminated by the on-device chamber
        if (cfg.displayDriver != DisplayDriver.AUTO) {
            val chamberBlocked = chamber != null && !chamber.isDriverSupported(cfg.displayDriver)
            val forced = when {
                chamberBlocked -> chamber?.bestSurvivingDriver(preferX11ForDesktop = cfg.guiTier != com.entropic.linux.data.GuiTier.ENTROPIC)
                    ?: DisplayDriver.X11_ZINK_HWC
                cfg.displayDriver.isWayland && !hwcLoaded -> DisplayDriver.WEBVIEW_FLOOR
                else -> cfg.displayDriver
            }
            val msg = if (chamberBlocked) {
                "Elimination Chamber stepped ${cfg.displayDriver.displayLabel} -> ${forced.displayLabel}"
            } else {
                "Manual lock: ${forced.displayLabel} (hwcLoaded=$hwcLoaded, dmabufExport=$hasHostDmabuf)"
            }
            onLog("[DRIVER:PROBE] $msg")
            return DisplayDriverScorecard(forced, 1.0, vkCaps, hasGuestWayland, hasGuestXwayland, hasGuestXvfb, msg)
        }

        val candidates = mutableListOf<Pair<DisplayDriver, Double>>()
        fun chamberAllows(d: DisplayDriver): Boolean = chamber == null || chamber.isDriverSupported(d)

        // Driver-aware X11 vs Wayland selection for GuiTier.ENTROPIC:
        // Match the display server to the actually detected/verified GPU pipe (effectivePipe).
        if (cfg.guiTier == com.entropic.linux.data.GuiTier.ENTROPIC && caps.canRunGui) {
            val useZeroCopyWayland = effectivePipe in setOf(GpuPipe.TURNIP_ZINK, GpuPipe.PANVK_ZINK) &&
                hwcLoaded && hasAsurface && hasHostDmabuf &&
                chamberAllows(DisplayDriver.WAYLAND_DMABUF)
            val useSwWayland = effectivePipe == GpuPipe.SOFTWARE &&
                hwcLoaded && hasAsurface &&
                chamberAllows(DisplayDriver.WAYLAND_SHM)
            val driverChoice: Pair<DisplayDriver, String>? = when {
                useZeroCopyWayland -> DisplayDriver.WAYLAND_DMABUF to
                    "verified DMA-BUF zero-copy on ${effectivePipe.wireValue}"
                effectivePipe != GpuPipe.SOFTWARE && chamberAllows(DisplayDriver.X11_ZINK_HWC) ->
                    DisplayDriver.X11_ZINK_HWC to
                        "native X11 DATUM matched to ${effectivePipe.wireValue} (no verified DMA-BUF)"
                useSwWayland -> DisplayDriver.WAYLAND_SHM to
                    "lightweight Wayland SHM DATUM on software pipe"
                chamberAllows(DisplayDriver.X11_SW_HWC) -> DisplayDriver.X11_SW_HWC to
                    "X11 software floor"
                else -> null
            }
            if (driverChoice != null) {
                val (selectedDrv, reason) = driverChoice
                val score = when (selectedDrv) {
                    DisplayDriver.WAYLAND_DMABUF -> 0.99
                    DisplayDriver.X11_ZINK_HWC -> 0.97
                    DisplayDriver.WAYLAND_SHM -> 0.93
                    else -> 0.85
                }
                val summary = "${selectedDrv.displayLabel} (Entropic auto: $reason)"
                onLog("[DRIVER:PROBE] Selected $summary")
                return DisplayDriverScorecard(
                    selected = selectedDrv,
                    score = score,
                    hostVkCaps = vkCaps,
                    hasGuestWayland = hasGuestWayland || selectedDrv.isWayland,
                    hasGuestXwayland = hasGuestXwayland,
                    hasGuestXvfb = hasGuestXvfb,
                    summary = summary
                )
            }
        }

        // Hard Reliability Gate: in AUTO mode for Thin/Fat, keep X11-native desktops (XFCE/MATE/LXQt) on X11_ZINK_HWC
        // unless a native Wayland compositor/DE is installed; explicit Wayland picks are honored above.
        // 1. Native Wayland + DMA-BUF Zero-Copy (guest entropic-wl-presentd -> Host Vulkan PKT_DMABUF_COMMIT)
        if (chamberAllows(DisplayDriver.WAYLAND_DMABUF) && hwcLoaded && hasAsurface && hasHostDmabuf && hasGuestWayland && hasNativeWaylandDe && effectivePipe != GpuPipe.SOFTWARE) {
            val rStab = 0.98
            val sSpd = 1.0
            val eZero = 1.0
            candidates += DisplayDriver.WAYLAND_DMABUF to (0.50 * rStab + 0.35 * sSpd + 0.15 * eZero)
        }

        // 2. Native Wayland + wl_shm NEON HWC (guest entropic-wl-presentd -> libentropic_hwc.so)
        if (chamberAllows(DisplayDriver.WAYLAND_SHM) && hwcLoaded && hasAsurface && hasGuestWayland && hasNativeWaylandDe) {
            val rStab = 0.96
            val sSpd = 1.0 // R7-P6b: the old 0.88*speedFactor+0.12 always evaluated to exactly this
            val eZero = 0.50
            candidates += DisplayDriver.WAYLAND_SHM to (0.50 * rStab + 0.35 * sSpd + 0.15 * eZero)
        }

        // 3. X11 Turnip/Zink + HWC (native match for XFCE/MATE/LXQt-Openbox)
        if (chamberAllows(DisplayDriver.X11_ZINK_HWC) && caps.canRunGui && effectivePipe != GpuPipe.SOFTWARE) {
            val nativeX11De = cfg.deFlavor in setOf(DesktopFlavor.XFCE, DesktopFlavor.MATE, DesktopFlavor.LXQT)
            val rStab = if (nativeX11De) 0.98 else 0.90
            val sSpd = 0.86
            val eZero = 0.35
            candidates += DisplayDriver.X11_ZINK_HWC to (0.50 * rStab + 0.35 * sSpd + 0.15 * eZero)
        }

        // 4. X11 Safe 2D + HWC (universal reliable floor)
        if (chamberAllows(DisplayDriver.X11_SW_HWC) && caps.canRunGui) {
            val rStab = 0.95
            val sSpd = 0.72
            val eZero = 0.20
            candidates += DisplayDriver.X11_SW_HWC to (0.50 * rStab + 0.35 * sSpd + 0.15 * eZero)
        }

        // 5. Hardware WebView Floor
        candidates += DisplayDriver.WEBVIEW_FLOOR to 0.55

        val winner = candidates.maxByOrNull { it.second } ?: (DisplayDriver.X11_SW_HWC to 0.75)
        val summary = buildString {
            append("${winner.first.displayLabel} (score=${"%.2f".format(winner.second)}")
            append(", vkDmabuf=${if (hasHostDmabuf) "yes" else "no"}")
            append(", xwl=${if (hasGuestXwayland) "yes" else "no"}")
            append(", pipe=${effectivePipe.wireValue})")
        }
        onLog("[DRIVER:PROBE] Selected $summary")
        return DisplayDriverScorecard(
            selected = winner.first,
            score = winner.second,
            hostVkCaps = vkCaps,
            hasGuestWayland = hasGuestWayland,
            hasGuestXwayland = hasGuestXwayland,
            hasGuestXvfb = hasGuestXvfb,
            summary = summary
        )
    }

    private fun hasGuestBin(rootfs: File, name: String): Boolean {
        if (!rootfs.isDirectory) return false
        return listOf("usr/bin/$name", "bin/$name", "usr/local/bin/$name").any { File(rootfs, it).exists() }
    }

    private fun hasGuestLibOrBin(rootfs: File, name: String): Boolean {
        if (!rootfs.isDirectory) return false
        if (hasGuestBin(rootfs, name)) return true
        val libDirs = listOf("usr/lib/aarch64-linux-gnu", "usr/lib64", "usr/lib", "lib")
        return libDirs.any { rel ->
            val d = File(rootfs, rel)
            d.isDirectory && (d.list()?.any { it.startsWith(name) } == true)
        }
    }
}
