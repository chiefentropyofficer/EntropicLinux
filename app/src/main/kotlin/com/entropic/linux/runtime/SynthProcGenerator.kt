package com.entropic.linux.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.SystemClock
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.GuiTier
import com.entropic.linux.data.LaunchMode
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address

data class SynthMountFiles(
    val procStat: File,
    val procLoadAvg: File,
    val procUptime: File,
    val procMemInfo: File,
    val resolvConf: File,
    val displayEnv: File
)

class SynthProcGenerator(private val context: Context) {

    fun generateAll(
        config: DistroRuntimeConfig,
        safeGraphicsOverride: Boolean,
        activePipe: GpuPipe = config.gpuPipe,
        abiKey: String = "",
        caps: DeviceCaps? = null,
        ladderResolver: GpuLadderResolver? = null,
        launchModeOverride: LaunchMode? = null,
        distroId: String? = null,
        preserveLiveState: Boolean = false
    ): SynthMountFiles {
        val runtimeDir = if (!distroId.isNullOrBlank()) {
            EntropicContracts.nodeRuntimeDir(context, distroId)
        } else {
            EntropicContracts.entropicRuntimeDir(context)
        }
        val synthDir = File(runtimeDir, "synth_proc").apply { mkdirs() }
        val effectiveCaps = caps ?: HardwareProbe(context).probe()
        val cpuCount = effectiveCaps.totalCpuCount.coerceAtLeast(1)

        // All bind-mounted runtime files are written atomically (tmp + rename): a
        // mid-session regeneration of a LIVE hydrant must never expose a truncated
        // /proc/stat, /proc/meminfo or /etc/resolv.conf to the running guest. A failed
        // write FAILS LOUDLY (IllegalStateException): a silently skipped file left the
        // guest booting with the REAL host /proc/meminfo and no DNS while the deploy was
        // reported successful.
        fun atomicOrFail(target: File, content: String) {
            // Trust the write's own result: a silent failure previously left the OLD
            // non-empty file in place and the existence check passed it off as fresh
            // (stale display.env / meminfo on a LIVE hydrant). Empty content is never
            // legitimate for these files, so length is a belt-and-braces check.
            val landed = EntropicContracts.writeTextAtomic(target, content)
            if (!landed || !target.isFile || target.length() == 0L) {
                throw IllegalStateException("Failed to write runtime file ${target.absolutePath} (disk full or permission?)")
            }
        }
        val statFile = File(synthDir, "stat")
        atomicOrFail(statFile, buildSyntheticProcStat(cpuCount))
        val loadAvgFile = File(synthDir, "loadavg")
        atomicOrFail(loadAvgFile, "0.15 0.12 0.10 1/256 1024\n")
        val uptimeSec = SystemClock.elapsedRealtime() / 1000.0
        val idleSec = uptimeSec * cpuCount * 0.75
        val uptimeFile = File(synthDir, "uptime")
        atomicOrFail(uptimeFile, String.format(java.util.Locale.US, "%.2f %.2f\n", uptimeSec, idleSec))
        val resolvFile = File(runtimeDir, "resolv.conf")
        atomicOrFail(resolvFile, buildLiveResolvConf())
        val resolvedDriver = if (config.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            config.displayDriver
        } else {
            config.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
        }
        val forceSoftware = safeGraphicsOverride ||
            resolvedDriver == com.entropic.linux.data.DisplayDriver.X11_SW_HWC ||
            resolvedDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR
        val effectivePipe = if (forceSoftware) GpuPipe.SOFTWARE else activePipe
        val distroDef = distroId?.let { runCatching { com.entropic.linux.data.DistroCatalog(context).findById(it) }.getOrNull() }
        val vramPlan = VramBudgetPolicy.resolvePlan(effectiveCaps, distroDef, config, effectivePipe, resolvedDriver)
        val memInfoFile = File(synthDir, "meminfo")
        atomicOrFail(memInfoFile, buildSyntheticProcMemInfo(vramPlan.splitSystemRamMb, effectiveCaps))
        val displayEnvFile = File(runtimeDir, EntropicContracts.FILE_DISPLAY_ENV)
        atomicOrFail(
            displayEnvFile,
            buildDisplayEnv(
                config, forceSoftware, effectivePipe, abiKey, effectiveCaps,
                ladderResolver, launchModeOverride, distroId, preserveLiveState
            )
        )

        return SynthMountFiles(
            procStat = statFile,
            procLoadAvg = loadAvgFile,
            procUptime = uptimeFile,
            procMemInfo = memInfoFile,
            resolvConf = resolvFile,
            displayEnv = displayEnvFile
        )
    }

    fun writeDisplayEnvOnly(
        config: DistroRuntimeConfig,
        safeGraphicsOverride: Boolean,
        activePipe: GpuPipe = config.gpuPipe,
        abiKey: String = "",
        caps: DeviceCaps? = null,
        ladderResolver: GpuLadderResolver? = null,
        launchModeOverride: LaunchMode? = null,
        distroId: String? = null,
        preserveLiveState: Boolean = false
    ): File {
        val effectiveCaps = caps ?: HardwareProbe(context).probe()
        val runtimeDir = if (!distroId.isNullOrBlank()) {
            EntropicContracts.nodeRuntimeDir(context, distroId)
        } else {
            EntropicContracts.entropicRuntimeDir(context)
        }
        val displayEnvFile = File(runtimeDir, EntropicContracts.FILE_DISPLAY_ENV)
        // Same loud-failure contract as generateAll: a stale display.env previously
        // survived silently while the caller logged "Updated display settings".
        val landed = EntropicContracts.writeTextAtomic(
            displayEnvFile,
            buildDisplayEnv(
                config, safeGraphicsOverride, activePipe, abiKey, effectiveCaps,
                ladderResolver, launchModeOverride, distroId, preserveLiveState
            )
        )
        if (!landed || !displayEnvFile.isFile) {
            throw IllegalStateException("Failed to write display.env for ${if (distroId.isNullOrBlank()) "shared" else distroId} runtime (disk full or permission?)")
        }
        return displayEnvFile
    }

    fun resolveEffectiveDisplayGeometry(
        config: DistroRuntimeConfig,
        effectivePipe: GpuPipe
    ): Triple<Int, Int, Int> {
        val isLowSpec2D = effectivePipe == GpuPipe.SOFTWARE && !config.forceNativeResOnSoftware
        val baseW = if (isLowSpec2D) 1280 else config.displayWidth
        val baseH = if (isLowSpec2D) 720 else config.displayHeight
        val dpi = (if (isLowSpec2D) 96 else config.displayDpi).coerceIn(96, 168)
        val rawHi = maxOf(baseW, baseH).coerceAtLeast(640)
        val rawLo = minOf(baseW, baseH).coerceAtLeast(480)
        // Enforce aspect-preserving HWC single-SSPP ceiling (2560px long edge) + 8px SIMD/Xvfb alignment
        // so native phone panels (e.g. 2664x1200 -> 2560x1152, 2340x1080 -> 2336x1080) always launch cleanly.
        val maxLong = 2560
        val (cappedHi, cappedLo) = if (rawHi > maxLong) {
            val scale = maxLong.toDouble() / rawHi.toDouble()
            maxLong to (rawLo * scale).toInt()
        } else {
            rawHi to rawLo
        }
        val hi = ((cappedHi / 8) * 8).coerceIn(640, maxLong)
        val lo = ((cappedLo / 8) * 8).coerceIn(480, 1600)
        return if (config.displayOrientation == "portrait") {
            Triple(lo, hi, dpi)
        } else {
            Triple(hi, lo, dpi)
        }
    }

    private fun buildSyntheticProcStat(cpuCount: Int): String = buildString {
        appendLine("cpu  1000 100 500 50000 100 0 50 0 0 0")
        for (i in 0 until cpuCount) {
            appendLine("cpu$i 125 12 62 6250 12 0 6 0 0 0")
        }
        appendLine("intr 10000")
        appendLine("ctxt 50000")
        appendLine("btime ${(System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000L}")
        appendLine("processes 1024")
        appendLine("procs_running 1")
        appendLine("procs_blocked 0")
    }

    private fun buildSyntheticProcMemInfo(splitSystemRamMb: Int, caps: DeviceCaps): String {
        val totalKb = splitSystemRamMb.toLong().coerceAtLeast(512L) * 1024L
        val hostAvailKb = (caps.availRamBytes / 1024L).coerceAtLeast(256L * 1024L)
        val availKb = hostAvailKb.coerceAtMost(totalKb)
        val freeKb = (availKb / 2L).coerceAtLeast(64L * 1024L).coerceAtMost(totalKb)
        val cachedKb = (availKb - freeKb).coerceAtLeast(0L)
        val hostLines = runCatching { File("/proc/meminfo").readLines() }.getOrNull()
        if (!hostLines.isNullOrEmpty()) {
            return buildString {
                for (line in hostLines) {
                    when {
                        line.startsWith("MemTotal:") -> appendLine(String.format(java.util.Locale.US, "MemTotal:       %8d kB", totalKb))
                        line.startsWith("MemFree:") -> appendLine(String.format(java.util.Locale.US, "MemFree:        %8d kB", freeKb))
                        line.startsWith("MemAvailable:") -> appendLine(String.format(java.util.Locale.US, "MemAvailable:   %8d kB", availKb))
                        else -> appendLine(line)
                    }
                }
            }
        }
        return buildString {
            appendLine(String.format(java.util.Locale.US, "MemTotal:       %8d kB", totalKb))
            appendLine(String.format(java.util.Locale.US, "MemFree:        %8d kB", freeKb))
            appendLine(String.format(java.util.Locale.US, "MemAvailable:   %8d kB", availKb))
            appendLine("Buffers:           32768 kB")
            appendLine(String.format(java.util.Locale.US, "Cached:         %8d kB", cachedKb))
            appendLine("SwapTotal:             0 kB")
            appendLine("SwapFree:              0 kB")
        }
    }

    private fun isPhantomMonitorDisabled(): Boolean =
        PhantomProcessGate.isUnlocked(context)

    private fun buildLiveResolvConf(): String {
        val dnsServers = linkedSetOf<String>()
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork
            val props = if (network != null) cm.getLinkProperties(network) else null
            props?.dnsServers?.forEach { addr ->
                val host = addr.hostAddress
                if (!host.isNullOrBlank() && (addr is Inet4Address || addr is Inet6Address)) {
                    dnsServers += host.substringBefore('%')
                }
            }
        }
        if (dnsServers.isEmpty()) {
            dnsServers += "1.1.1.1"
            dnsServers += "8.8.8.8"
        }
        return buildString {
            appendLine("# Auto-generated by EntropicLinux SynthProcGenerator")
            dnsServers.forEach { appendLine("nameserver $it") }
        }
    }

    private fun buildDisplayEnv(
        config: DistroRuntimeConfig,
        safeGraphicsOverride: Boolean,
        activePipe: GpuPipe,
        abiKey: String,
        caps: DeviceCaps,
        ladderResolver: GpuLadderResolver?,
        launchModeOverride: LaunchMode?,
        distroId: String? = null,
        preserveLiveState: Boolean = false
    ): String {
        val resolvedDriver = if (config.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            config.displayDriver
        } else {
            config.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
        }
        val forceSoftware = safeGraphicsOverride ||
            resolvedDriver == com.entropic.linux.data.DisplayDriver.X11_SW_HWC ||
            resolvedDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR
        val effectivePipe = if (forceSoftware) GpuPipe.SOFTWARE else activePipe
        val effectiveMode = when {
            launchModeOverride != null -> launchModeOverride
            resolvedDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR -> LaunchMode.HEADLESS_WEB
            else -> config.launchMode
        }
        val (w, h, dpi) = resolveEffectiveDisplayGeometry(config, effectivePipe)
        val dispNum = if (!distroId.isNullOrBlank()) EntropicContracts.displaySlotFor(context, distroId) else 0
        val dispStr = ":$dispNum"

        val qtScale = when {
            dpi >= 168 -> "1.5"
            dpi >= 144 -> "1.25"
            dpi >= 120 -> "1.1"
            else -> "1.0"
        }
        // Keep GDK_SCALE=1 so GTK3/MATE/XFCE scale cleanly via Xft.dpi without 2x * 1.75x panel blowup
        val gdkScale = "1"

        val sealedAdapter = distroId?.takeIf { it.isNotBlank() }?.let {
            com.entropic.linux.conduit.ConduitAdapterStore.loadPrimary(context, it)
        }?.takeIf { ad ->
            ad.scorecard.pixelGatePassed &&
                !forceSoftware &&
                ad.resolvedGpuPipe == effectivePipe &&
                (config.displayDriver == com.entropic.linux.data.DisplayDriver.AUTO ||
                    ad.resolvedDisplayDriver == resolvedDriver ||
                    resolvedDriver.isWayland)
        }

        val pipeEnv = if (ladderResolver != null && abiKey.isNotBlank()) {
            ladderResolver.buildPipeEnv(effectivePipe, abiKey, config, caps, forceSoftware)
        } else {
            if (effectivePipe == GpuPipe.SOFTWARE) {
                mapOf(
                    "LIBGL_ALWAYS_SOFTWARE" to "1",
                    "GALLIUM_DRIVER" to "llvmpipe",
                    "GSK_RENDERER" to "cairo",
                    "QT_QUICK_BACKEND" to "software",
                    "LP_NUM_THREADS" to caps.perfCoreCount.coerceIn(1, 6).toString()
                )
            } else {
                mapOf(
                    "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                    "GALLIUM_DRIVER" to "zink",
                    "TU_DEBUG" to "noconform",
                    "MESA_VK_WSI_PRESENT_MODE" to "fifo"
                )
            }
        }

        val vaBackend = when (effectivePipe) {
            GpuPipe.TURNIP_ZINK, GpuPipe.FREEDRENO -> "kgsl"
            else -> "inline"
        }

        val distroDef = distroId?.let { runCatching { com.entropic.linux.data.DistroCatalog(context).findById(it) }.getOrNull() }
        val vramPlan = VramBudgetPolicy.resolvePlan(caps, distroDef, config, effectivePipe, resolvedDriver)
        val runtimeDir = if (!distroId.isNullOrBlank()) {
            EntropicContracts.nodeRuntimeDir(context, distroId)
        } else {
            EntropicContracts.entropicRuntimeDir(context)
        }
        // When regenerating state for a hydrant that is (or may be) live, never re-zero the
        // VRAM ledger the running guest is atomically maintaining (zeroing it mid-session
        // makes the VK VRAM layer re-advertise the full budget) and never wipe quarantined
        // glovebox fault entries (they would re-enable faulty GPU pipelines).
        if (!(preserveLiveState && File(runtimeDir, "vram_ledger.shm").isFile)) {
            writeVramLedgerInit(File(runtimeDir, "vram_ledger.shm"), vramPlan.resolvedVramMb)
        }
        val gbFile = File(runtimeDir, EntropicContracts.FILE_GLOVEBOX_SHM)
        if (sealedAdapter != null) {
            // Preserve live runtime-trapped Vulkan fault quarantines across session restarts
            val mergedGb = LinkedHashMap<String, com.entropic.linux.conduit.GloveboxEntryRecord>()
            sealedAdapter.gloveboxEntries.forEach { mergedGb[it.commName] = it }
            com.entropic.linux.conduit.GloveboxIo.readShm(gbFile)?.entries
                ?.filter { it.faultCount > 0 && it.commName.isNotBlank() }
                ?.forEach { live ->
                    val cur = mergedGb[live.commName]
                    mergedGb[live.commName] = if (cur == null) live else cur.copy(
                        policyMask = cur.policyMask or live.policyMask,
                        faultMask = cur.faultMask or live.faultMask,
                        faultCount = maxOf(cur.faultCount, live.faultCount)
                    )
                }
            com.entropic.linux.conduit.GloveboxIo.writeShm(
                gbFile,
                sealedAdapter.gloveboxGlobalMask,
                mergedGb.values.toList()
            )
            if (sealedAdapter.compiledDriconf.isNotEmpty()) {
                writeCustomMesaDrirc(File(runtimeDir, "driconf/00-entropic.conf"), sealedAdapter.compiledDriconf)
            } else {
                writeMesaDrirc(File(runtimeDir, "driconf/00-entropic.conf"), vramPlan.resolvedVramMb)
            }
        } else {
            // No sealed adapter: preserve live fault quarantines instead of wiping them —
            // a heal/diagnostics run against a live hydrant must not re-enable faulty
            // GPU pipelines the runtime had already trapped.
            val liveFaultEntries = if (preserveLiveState) {
                com.entropic.linux.conduit.GloveboxIo.readShm(gbFile)?.entries
                    ?.filter { it.faultCount > 0 && it.commName.isNotBlank() }
                    .orEmpty()
            } else {
                emptyList()
            }
            com.entropic.linux.conduit.GloveboxIo.writeShm(
                gbFile,
                0,
                liveFaultEntries
            )
            if (forceSoftware) {
                runCatching { File(runtimeDir, "driconf/00-entropic.conf").delete() }
            } else {
                writeMesaDrirc(File(runtimeDir, "driconf/00-entropic.conf"), vramPlan.resolvedVramMb)
            }
        }

        val shaderCacheMb = (vramPlan.resolvedVramMb / 4).coerceIn(64, 1024)
        val minShmMb = if (w * h > 2_100_000) 128 else 64
        val shmMaxMb = (vramPlan.resolvedVramMb / 2).coerceIn(minShmMb, 1024)
        val enableVkLayer = config.vramEnforcement == com.entropic.linux.data.VramEnforcement.STRICT &&
            effectivePipe != GpuPipe.SOFTWARE
        val compactProcs = if (!isPhantomMonitorDisabled()) 1 else 0
        val uiDensity = String.format(
            java.util.Locale.US,
            "%.2f",
            context.resources.displayMetrics.density.coerceIn(1.0f, 4.0f)
        )
        val isTv = isTelevisionDevice()
        // Part B1: Entropic & Thin use DATUM visual tokens; Fat keeps native distro identity.
        // R14 (audit M-27/GS-4): the unreachable ENTROPIC_FAT_DATUM_OVERRIDE toggle was removed.
        val datumActive = config.guiTier != GuiTier.FAT

        return buildString {
            appendLine("export DISPLAY=\"$dispStr\"")
            appendLine("export ENTROPIC_DISPLAY_NUM=\"$dispNum\"")
            appendLine("export ENTROPIC_DISPLAY_WIDTH=\"$w\"")
            appendLine("export ENTROPIC_DISPLAY_HEIGHT=\"$h\"")
            appendLine("export ENTROPIC_DPI=\"$dpi\"")
            appendLine("export ENTROPIC_TARGET_FPS=\"${caps.nativeRefreshHz}\"")
            appendLine("export ENTROPIC_UI_DENSITY=\"$uiDensity\"")
            appendLine("export ENTROPIC_UI_TV=\"${if (isTv) 1 else 0}\"")
            appendLine("export ENTROPIC_DATUM_ROOT=\"/opt/entropic/datum\"")
            appendLine("export ENTROPIC_DATUM_THEME=\"graphite\"")
            appendLine("export ENTROPIC_DATUM_ACTIVE=\"${if (datumActive) 1 else 0}\"")
            appendLine("export QT_SCALE_FACTOR=\"$qtScale\"")
            appendLine("export GDK_SCALE=\"$gdkScale\"")
            appendLine("export ENTROPIC_ACTIVE_PIPE=\"${effectivePipe.wireValue}\"")
            appendLine("export ENTROPIC_DISPLAY_DRIVER=\"${resolvedDriver.wireValue}\"")
            appendLine("export ENTROPIC_LAUNCH_MODE=\"${effectiveMode.wireValue}\"")
            appendLine("export ENTROPIC_GUI_TIER=\"${config.guiTier.wireValue}\"")
            appendLine("export ENTROPIC_GUI_WM_SAFE=\"${if (config.guiWmSafe) 1 else 0}\"")
            appendLine("export ENTROPIC_VRAM_MB=\"${vramPlan.resolvedVramMb}\"")
            appendLine("export ENTROPIC_SPLIT_RAM_MB=\"${vramPlan.splitSystemRamMb}\"")
            appendLine("export ENTROPIC_SHM_MAX_MB=\"$shmMaxMb\"")
            appendLine("export ENTROPIC_VRAM_ENFORCEMENT=\"${config.vramEnforcement.wireValue}\"")
            appendLine("export ENTROPIC_COMPACT_PROCS=\"$compactProcs\"")
            appendLine("export MESA_SHADER_CACHE_MAX_SIZE=\"${shaderCacheMb}M\"")
            appendLine("export DRIRC_CONFIGDIR=\"/tmp/entropic/driconf\"")
            appendLine("export VK_ADD_LAYER_PATH=\"/tmp/entropic/vk_layers\"")
            if (enableVkLayer) {
                appendLine("export ENABLE_ENTROPIC_VRAM=\"1\"")
            }
            appendLine("export ENTROPIC_SAFE_GRAPHICS=\"${if (effectivePipe == GpuPipe.SOFTWARE) 1 else 0}\"")
            appendLine("export ENTROPIC_LOW_SPEC_2D=\"${if (effectivePipe == GpuPipe.SOFTWARE && !config.forceNativeResOnSoftware) 1 else 0}\"")
            // Decoupled from SAFE_GRAPHICS: hardware MediaCodec DSP works even on Rung 6 2D
            appendLine("export ENTROPIC_VAAPI_ENABLE=\"${if (config.vaapiEnabled) 1 else 0}\"")
            appendLine("export TERMUX_VA_GPU_BACKEND=\"$vaBackend\"")
            appendLine("export SDL_AUDIODRIVER=\"alsa\"")
            appendLine("export AUDIODEV=\"default\"")
            appendLine("export PULSE_AUTOSPAWN=\"0\"")
            appendLine("export PIPEWIRE_RUNTIME_DIR=\"/nonexistent\"")
            appendLine("export ENTROPIC_PIN_PERF_CORES=\"${if (config.pinPerfCores) 1 else 0}\"")
            appendLine("export ENTROPIC_PERF_CORES=\"${caps.perfCoreMask}\"")
            // Part C §2/§4/§6: DATUM overlay lookup, guarded FONTCONFIG_FILE (never FONTCONFIG_PATH), and toolkit themes
            appendLine("if [ -d \"/opt/entropic/datum/share\" ]; then")
            appendLine("  case \":\${XDG_DATA_DIRS:-/usr/local/share:/usr/share}:\" in")
            appendLine("    *:/opt/entropic/datum/share:*) ;;")
            appendLine("    *) export XDG_DATA_DIRS=\"/opt/entropic/datum/share:\${XDG_DATA_DIRS:-/usr/local/share:/usr/share}\" ;;")
            appendLine("  esac")
            appendLine("fi")
            appendLine("if [ -f \"/opt/entropic/datum/etc/fonts/fonts.conf\" ]; then")
            appendLine("  export FONTCONFIG_FILE=\"/opt/entropic/datum/etc/fonts/fonts.conf\"")
            appendLine("fi")
            if (datumActive) {
                appendLine("if [ -d \"/opt/entropic/datum/share/themes/DATUM/gtk-3.0\" ]; then")
                appendLine("  export GTK_THEME=\"DATUM\"")
                appendLine("fi")
                appendLine("if [ -f \"/opt/entropic/datum/share/qt6ct/colors/DATUM.conf\" ]; then")
                appendLine("  export QT_STYLE_OVERRIDE=\"Fusion\"")
                appendLine("  if [ -d /usr/lib/aarch64-linux-gnu/qt6/plugins/platformthemes ] || [ -d /usr/lib/qt6/plugins/platformthemes ] || command -v qt6ct >/dev/null 2>&1; then")
                appendLine("    export QT_QPA_PLATFORMTHEME=\"qt6ct\"")
                appendLine("  elif [ -d /usr/lib/aarch64-linux-gnu/qt5/plugins/platformthemes ] || [ -d /usr/lib/qt5/plugins/platformthemes ] || command -v qt5ct >/dev/null 2>&1; then")
                appendLine("    export QT_QPA_PLATFORMTHEME=\"qt5ct\"")
                appendLine("  fi")
                appendLine("fi")
            } else {
                appendLine("unset GTK_THEME QT_QPA_PLATFORMTHEME QT_STYLE_OVERRIDE")
            }
            if (effectivePipe != GpuPipe.SOFTWARE) {
                // Guarantee clean-chrome desktop panels (run_clean_gui_proc) never leak software flags into user terminals/apps
                appendLine("unset LIBGL_ALWAYS_SOFTWARE QT_QUICK_BACKEND GDK_GL GSK_RENDERER")
                if (resolvedDriver.isWayland) {
                    appendLine("unset LIBGL_DRI3_DISABLE QT_XCB_GL_INTEGRATION")
                    appendLine("export XDG_RUNTIME_DIR=\"/tmp/entropic\"")
                    appendLine("export WAYLAND_DISPLAY=\"wayland-0\"")
                    appendLine("export XDG_SESSION_TYPE=\"wayland\"")
                    appendLine("export GDK_BACKEND=\"wayland,x11\"")
                    appendLine("export QT_QPA_PLATFORM=\"wayland;xcb\"")
                    appendLine("export SDL_VIDEODRIVER=\"wayland,x11\"")
                } else {
                    appendLine("export LIBGL_DRI3_DISABLE=\"1\"")
                }
            } else {
                // Strict Safe 2D isolation: strip all GPU vault and hardware driver overrides cleanly
                appendLine("unset LD_LIBRARY_PATH LIBGL_DRIVERS_PATH __EGL_VENDOR_LIBRARY_DIRS VK_ICD_FILENAMES VK_DRIVER_FILES ENABLE_ENTROPIC_VRAM MESA_LOADER_DRIVER_OVERRIDE TU_DEBUG FD_DEV_FEATURES ZINK_DESCRIPTORS QT_XCB_GL_INTEGRATION")
            }
            pipeEnv.forEach { (k, v) ->
                appendLine("export $k=\"$v\"")
            }
            if (sealedAdapter != null) {
                // Apply sealed Rubik's Cube adapter overrides (e.g., measured UBWC/GMEM/sync-readback recipes)
                sealedAdapter.compiledEnvUnset.forEach { k -> appendLine("unset $k") }
                sealedAdapter.compiledEnvSet.forEach { (k, v) ->
                    if (k != "ENTROPIC_DISPLAY_DRIVER" && k != "ENTROPIC_LAUNCH_MODE") {
                        appendLine("export $k=\"$v\"")
                    }
                }
                appendLine("export ENTROPIC_ADAPTER_SCORE=\"${sealedAdapter.scorecard.percentage}\"")
            }
            // Re-assert active DisplayDriver WSI contract AFTER sealedAdapter so switching X11 <-> Wayland
            // works seamlessly even before rebuilding the adapter.
            if (resolvedDriver.isWayland) {
                appendLine("unset LIBGL_DRI3_DISABLE QT_XCB_GL_INTEGRATION")
                appendLine("export XDG_RUNTIME_DIR=\"/tmp/entropic\"")
                appendLine("export WAYLAND_DISPLAY=\"wayland-0\"")
                appendLine("export XDG_SESSION_TYPE=\"wayland\"")
                appendLine("export GDK_BACKEND=\"wayland,x11\"")
                appendLine("export QT_QPA_PLATFORM=\"wayland;xcb\"")
                appendLine("export SDL_VIDEODRIVER=\"wayland,x11\"")
                if (effectivePipe != GpuPipe.SOFTWARE && resolvedDriver == com.entropic.linux.data.DisplayDriver.WAYLAND_DMABUF) {
                    appendLine("unset MESA_VK_WSI_DEBUG")
                } else {
                    appendLine("export MESA_VK_WSI_DEBUG=\"sw\"")
                }
            } else if (resolvedDriver == com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC && effectivePipe != GpuPipe.SOFTWARE) {
                appendLine("unset WAYLAND_DISPLAY XDG_SESSION_TYPE")
                appendLine("export GDK_BACKEND=\"x11\"")
                appendLine("export QT_QPA_PLATFORM=\"xcb\"")
                appendLine("export LIBGL_DRI3_DISABLE=\"1\"")
            }
        }
    }

    private fun isTelevisionDevice(): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return true
        return runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }.getOrDefault(false)
    }

    private fun writeCustomMesaDrirc(drircFile: File, opts: Map<String, String>) {
        runCatching {
            drircFile.parentFile?.mkdirs()
            val body = opts.entries.joinToString("\n") { (k, v) ->
                "      <option name=\"$k\" value=\"$v\" />"
            }
            drircFile.writeText("<driconf>\n  <device>\n    <application name=\"Default\">\n$body\n    </application>\n  </device>\n</driconf>\n")
        }
    }

    private fun writeVramLedgerInit(ledgerFile: File, vramMb: Int) {
        runCatching {
            ledgerFile.parentFile?.mkdirs()
            val capBytes = vramMb.toLong() * 1024L * 1024L
            val bb = java.nio.ByteBuffer.allocate(2048).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0x45565231) // "EVR1"
            bb.putInt(0)          // pressure_level
            bb.putLong(capBytes)  // hard_cap_bytes
            bb.putLong(0L)        // vk_live_bytes
            bb.putLong(0L)        // raw_gpu_bytes
            bb.putLong(0L)        // host_shadow_bytes
            bb.putLong(capBytes)  // host_dynamic_budget
            bb.putLong(2L)        // reserved = ledger v2 (per-PID slot table at offset 64)
            ledgerFile.writeBytes(bb.array())
            android.system.Os.chmod(ledgerFile.absolutePath, 0x1B6) // 0666
        }
    }

    private fun writeMesaDrirc(drircFile: File, vramMb: Int) {
        runCatching {
            drircFile.parentFile?.mkdirs()
            val glThread = if (vramMb >= 512) "true" else "false"
            val minImg = if (vramMb >= 1024) "4" else "3"
            drircFile.writeText(
                """
                <driconf>
                  <device>
                    <application name="Default">
                      <option name="mesa_glthread" value="$glThread" />
                      <option name="vk_x11_override_min_image_count" value="$minImg" />
                    </application>
                  </device>
                </driconf>
                """.trimIndent() + "\n"
            )
        }
    }
}
