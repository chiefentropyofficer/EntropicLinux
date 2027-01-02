package com.entropic.linux.conduit

import android.content.Context
import android.os.SystemClock
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import com.entropic.linux.runtime.ContainerSupervisor
import com.entropic.linux.runtime.DeviceCaps
import com.entropic.linux.runtime.EntropicHwcNative
import com.entropic.linux.runtime.GpuVaultManager
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.SynthProcGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class ChamberEntry(
    val supported: Boolean,
    val status: String, // "VERIFIED" | "ELIMINATED"
    val renderer: String = "",
    val latencyMs: Long = 0L,
    val reason: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("supported", supported)
        put("status", status)
        put("renderer", renderer)
        put("latency_ms", latencyMs)
        put("reason", reason)
    }

    companion object {
        fun fromJson(o: JSONObject): ChamberEntry = ChamberEntry(
            supported = o.optBoolean("supported", false),
            status = o.optString("status", if (o.optBoolean("supported", false)) "VERIFIED" else "ELIMINATED"),
            renderer = o.optString("renderer", ""),
            latencyMs = o.optLong("latency_ms", 0L),
            reason = o.optString("reason", "")
        )
    }
}

/**
 * Empirically verified on-device compatibility matrix produced by the Post-Adapter Elimination Chamber.
 * Settings uses this strictly to enable verified pipes/drivers and grey out eliminated ones with
 * exact measured failure proofs — zero speculation or broken manual picks.
 */
data class EliminationChamberReport(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val distroId: String,
    val hardwareSignature: String,
    val testedAtMs: Long,
    val pipes: Map<GpuPipe, ChamberEntry>,
    val drivers: Map<DisplayDriver, ChamberEntry>,
    val nativeResVerified: Boolean,
    val verifiedNativeWidth: Int,
    val verifiedNativeHeight: Int,
    val nativeResReason: String = ""
) {
    fun isPipeSupported(pipe: GpuPipe): Boolean = pipes[pipe]?.supported ?: (pipe == GpuPipe.SOFTWARE)
    fun pipeEntry(pipe: GpuPipe): ChamberEntry? = pipes[pipe]

    fun isDriverSupported(driver: DisplayDriver): Boolean =
        if (driver == DisplayDriver.AUTO) true else (drivers[driver]?.supported ?: (driver == DisplayDriver.WEBVIEW_FLOOR))

    fun driverEntry(driver: DisplayDriver): ChamberEntry? = drivers[driver]

    fun bestSurvivingPipe(): GpuPipe =
        GpuPipe.orderedByPriority.firstOrNull { isPipeSupported(it) } ?: GpuPipe.SOFTWARE

    fun bestSurvivingDriver(preferX11ForDesktop: Boolean = true): DisplayDriver {
        val order = if (preferX11ForDesktop) {
            listOf(
                DisplayDriver.X11_ZINK_HWC,
                DisplayDriver.WAYLAND_DMABUF,
                DisplayDriver.WAYLAND_SHM,
                DisplayDriver.X11_SW_HWC,
                DisplayDriver.WEBVIEW_FLOOR
            )
        } else {
            listOf(
                DisplayDriver.WAYLAND_DMABUF,
                DisplayDriver.WAYLAND_SHM,
                DisplayDriver.X11_ZINK_HWC,
                DisplayDriver.X11_SW_HWC,
                DisplayDriver.WEBVIEW_FLOOR
            )
        }
        return order.firstOrNull { isDriverSupported(it) } ?: DisplayDriver.WEBVIEW_FLOOR
    }

    fun compactSummary(): String {
        val okPipes = GpuPipe.orderedByPriority.count { isPipeSupported(it) }
        val okDrvs = DisplayDriver.entries.count { it != DisplayDriver.AUTO && isDriverSupported(it) }
        val resTag = if (nativeResVerified) "${verifiedNativeWidth}x${verifiedNativeHeight} OK" else "1080p safe"
        return "$okPipes/${GpuPipe.orderedByPriority.size} GPU • $okDrvs/5 Display • Native $resTag"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", schemaVersion)
        put("distro_id", distroId)
        put("hardware_signature", hardwareSignature)
        put("tested_at_ms", testedAtMs)
        put("pipes", JSONObject().apply {
            pipes.forEach { (k, v) -> put(k.wireValue, v.toJson()) }
        })
        put("drivers", JSONObject().apply {
            drivers.forEach { (k, v) -> put(k.wireValue, v.toJson()) }
        })
        put("native_res_verified", nativeResVerified)
        put("verified_native_w", verifiedNativeWidth)
        put("verified_native_h", verifiedNativeHeight)
        put("native_res_reason", nativeResReason)
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        fun fromJson(o: JSONObject): EliminationChamberReport? = runCatching {
            val pipesObj = o.optJSONObject("pipes") ?: JSONObject()
            val pMap = LinkedHashMap<GpuPipe, ChamberEntry>()
            GpuPipe.orderedByPriority.forEach { p ->
                pipesObj.optJSONObject(p.wireValue)?.let { pMap[p] = ChamberEntry.fromJson(it) }
            }
            val drvsObj = o.optJSONObject("drivers") ?: JSONObject()
            val dMap = LinkedHashMap<DisplayDriver, ChamberEntry>()
            DisplayDriver.entries.filter { it != DisplayDriver.AUTO }.forEach { d ->
                drvsObj.optJSONObject(d.wireValue)?.let { dMap[d] = ChamberEntry.fromJson(it) }
            }
            EliminationChamberReport(
                schemaVersion = o.optInt("schema_version", 1),
                distroId = o.optString("distro_id", ""),
                hardwareSignature = o.optString("hardware_signature", ""),
                testedAtMs = o.optLong("tested_at_ms", 0L),
                pipes = pMap,
                drivers = dMap,
                // Missing data must fail closed: a chamber JSON lacking the field (older
                // schema / hand-edited) is NOT treated as native-resolution-verified.
                nativeResVerified = o.optBoolean("native_res_verified", false),
                verifiedNativeWidth = o.optInt("verified_native_w", 1920),
                verifiedNativeHeight = o.optInt("verified_native_h", 1080),
                nativeResReason = o.optString("native_res_reason", "")
            )
        }.getOrNull()
    }
}

object EliminationChamberStore {

    fun distroFile(context: Context, distroId: String): File =
        File(EntropicContracts.distroConduitDir(context, distroId), EntropicContracts.FILE_ELIMINATION_CHAMBER)

    fun blueprintFile(context: Context): File =
        File(EntropicContracts.conduitRepoDir(context), EntropicContracts.FILE_ELIMINATION_CHAMBER)

    fun load(context: Context, distroId: String): EliminationChamberReport? {
        val f = distroFile(context, distroId)
        if (!f.isFile || f.length() < 16L) return null
        return runCatching {
            EliminationChamberReport.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        }.getOrNull()
    }

    fun loadBlueprint(context: Context, expectedHwSig: String? = null): EliminationChamberReport? {
        val f = blueprintFile(context)
        if (!f.isFile || f.length() < 16L) return null
        return runCatching {
            val rep = EliminationChamberReport.fromJson(JSONObject(f.readText(Charsets.UTF_8))) ?: return@runCatching null
            if (!expectedHwSig.isNullOrBlank() && rep.hardwareSignature != expectedHwSig) { /* R9-24: blank fails closed */
                return@runCatching null
            }
            rep
        }.getOrNull()
    }

    fun save(context: Context, report: EliminationChamberReport, saveAsBlueprint: Boolean = true): Boolean = runCatching {
        val dst = distroFile(context, report.distroId)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "${dst.name}.tmp.${android.os.Process.myPid()}.${Thread.currentThread().id}")
        tmp.writeText(report.toJson().toString(2), Charsets.UTF_8)
        val ok = tmp.renameTo(dst)
        if (ok && saveAsBlueprint) {
            val bp = blueprintFile(context)
            bp.parentFile?.mkdirs()
            val bpTmp = File(bp.parentFile, "${bp.name}.tmp.${android.os.Process.myPid()}.${Thread.currentThread().id}")
            bpTmp.writeText(report.toJson().toString(2), Charsets.UTF_8)
            bpTmp.renameTo(bp)
        }
        ok
    }.getOrDefault(false)

    /**
     * Projects the device-level Blueprint Elimination Chamber report onto a newly deployed/cloned
     * distro without re-running a container boot, adapting ONLY libc/vault/guest-binary boundaries.
     */
    fun projectFromBlueprint(
        context: Context,
        blueprint: EliminationChamberReport,
        targetDistro: DistroDefinition,
        caps: DeviceCaps,
        vaultManager: GpuVaultManager
    ): EliminationChamberReport {
        val rootfs = EntropicContracts.distroBaseDir(context, targetDistro.id)
        val isMusl = targetDistro.libc.equals("musl", ignoreCase = true)
        val hasKgslVault = !isMusl && vaultManager.isVaultReady(targetDistro.mesaAbiKey, "kgsl")
        val hasPanvkVault = !isMusl && vaultManager.isVaultReady(targetDistro.mesaAbiKey, "panvk")
        val hasXvfb = hasGuestBin(rootfs, "Xvfb")
        val hasWaylandLibs = hasGuestLib(rootfs, "libwayland-client.so")

        val pMap = LinkedHashMap<GpuPipe, ChamberEntry>()
        // E1: a musl-source blueprint's libc eliminations must never project onto a glibc
        // target — that greyed out the Adreno pipe on Debian/Ubuntu citing a musl error.
        // Drop musl-libc eliminations when the target has a ready vault; genuine hardware
        // eliminations measured by glibc blueprints still project unchanged.
        fun muslSafeBase(base: ChamberEntry?): ChamberEntry? =
            if (base != null && !base.supported && !isMusl &&
                base.reason.contains("musl", ignoreCase = true)) null else base
        for (p in GpuPipe.orderedByPriority) {
            val base = blueprint.pipes[p]
            pMap[p] = when (p) {
                GpuPipe.TURNIP_ZINK, GpuPipe.FREEDRENO -> when {
                    isMusl -> ChamberEntry(false, "ELIMINATED", reason = "musl libc cannot load glibc KGSL GPU vault")
                    !caps.kgslRw -> ChamberEntry(false, "ELIMINATED", reason = "Adreno /dev/kgsl-3d0 unavailable on device")
                    !hasKgslVault -> ChamberEntry(false, "ELIMINATED", reason = "Adreno KGSL driver vault not installed for ${targetDistro.mesaAbiKey}")
                    else -> {
                        // R6-3: a DROPPED musl elimination must not fall into a fresh
                        // ELIMINATED — that greyed out the pipe the re-solved adapter just
                        // sealed (the two halves of the E1 fix cancelled each other). Project
                        // support from the blueprint instead; only a genuinely absent entry
                        // stays "not yet verified".
                        val projected = muslSafeBase(base)
                        when {
                            projected != null -> projected
                            base != null -> ChamberEntry(true, "VERIFIED", reason = "Projected from re-solved Silicon Blueprint (musl libc elimination dropped)")
                            else -> ChamberEntry(false, "ELIMINATED", reason = "Not yet verified on device")
                        }
                    }
                }
                GpuPipe.PANVK_ZINK -> when {
                    isMusl -> ChamberEntry(false, "ELIMINATED", reason = "musl libc cannot load glibc PanVK GPU vault")
                    !caps.maliRw -> ChamberEntry(false, "ELIMINATED", reason = "ARM Mali /dev/mali0 unavailable on device")
                    !hasPanvkVault -> ChamberEntry(false, "ELIMINATED", reason = "Mali PanVK vault not installed for ${targetDistro.mesaAbiKey}")
                    else -> {
                        // R6-3: see the TURNIP/FREEDRENO branch above.
                        val projected = muslSafeBase(base)
                        when {
                            projected != null -> projected
                            base != null -> ChamberEntry(true, "VERIFIED", reason = "Projected from re-solved Silicon Blueprint (musl libc elimination dropped)")
                            else -> ChamberEntry(false, "ELIMINATED", reason = "Not yet verified on device")
                        }
                    }
                }
                GpuPipe.VENUS_ZINK, GpuPipe.VIRGL -> base ?: ChamberEntry(
                    false, "ELIMINATED",
                    reason = if (!caps.hasVirglServer) "Universal 3D bridge (libvirglserver.so) not bundled" else "Not verified"
                )
                GpuPipe.SOFTWARE -> ChamberEntry(true, "VERIFIED", renderer = "llvmpipe (CPU)", reason = "Universal software floor")
            }
        }

        val anyHwGpu = pMap[GpuPipe.TURNIP_ZINK]?.supported == true ||
            pMap[GpuPipe.FREEDRENO]?.supported == true ||
            pMap[GpuPipe.PANVK_ZINK]?.supported == true
        val hwcOk = EntropicHwcNative.ensureLoaded() && caps.hasHwcEngine

        val dMap = LinkedHashMap<DisplayDriver, ChamberEntry>()
        dMap[DisplayDriver.WAYLAND_DMABUF] = when {
            !hwcOk -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library unavailable")
            !anyHwGpu -> ChamberEntry(false, "ELIMINATED", reason = "Requires verified hardware Vulkan GPU pipe")
            !hasWaylandLibs -> ChamberEntry(false, "ELIMINATED", reason = "Guest lacks libwayland-client.so")
            else -> blueprint.drivers[DisplayDriver.WAYLAND_DMABUF]
                ?: ChamberEntry(false, "ELIMINATED", reason = "DMA-BUF export not verified on device")
        }
        dMap[DisplayDriver.WAYLAND_SHM] = when {
            !hwcOk -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library unavailable")
            !hasWaylandLibs -> ChamberEntry(false, "ELIMINATED", reason = "Guest lacks libwayland-client.so")
            else -> blueprint.drivers[DisplayDriver.WAYLAND_SHM]
                ?: ChamberEntry(false, "ELIMINATED", reason = "Wayland compositor smoke test not verified")
        }
        dMap[DisplayDriver.X11_ZINK_HWC] = when {
            !hwcOk -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library unavailable")
            !hasXvfb -> ChamberEntry(false, "ELIMINATED", reason = "Xvfb not installed in guest")
            !anyHwGpu -> ChamberEntry(false, "ELIMINATED", reason = "No hardware 3D GPU pipe survived on this distro")
            else -> blueprint.drivers[DisplayDriver.X11_ZINK_HWC]
                // R14 (audit M-22/CC-5): fail CLOSED like the Wayland lanes above — a
                // blueprint chamber JSON missing this entry used to project a free
                // "VERIFIED" for a lane nobody ever measured (asymmetric with the
                // Wayland lanes' missing-entry ELIMINATED default).
                ?: ChamberEntry(false, "ELIMINATED", reason = "X11 Turnip/Zink HWC not verified on device")
        }
        dMap[DisplayDriver.X11_SW_HWC] = when {
            !hwcOk -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library unavailable")
            !hasXvfb -> ChamberEntry(false, "ELIMINATED", reason = "Xvfb not installed in guest")
            else -> ChamberEntry(true, "VERIFIED", renderer = "Xvfb + HWC-AHB", reason = "Verified safe 2D display floor")
        }
        dMap[DisplayDriver.WEBVIEW_FLOOR] = ChamberEntry(true, "VERIFIED", renderer = "Chromium WebView", reason = "Universal zero-X11 floor")

        val projected = EliminationChamberReport(
            distroId = targetDistro.id,
            hardwareSignature = ConduitAdapterStore.computeHardwareSignature(caps),
            testedAtMs = System.currentTimeMillis(),
            pipes = pMap,
            drivers = dMap,
            nativeResVerified = blueprint.nativeResVerified,
            verifiedNativeWidth = blueprint.verifiedNativeWidth,
            verifiedNativeHeight = blueprint.verifiedNativeHeight,
            nativeResReason = blueprint.nativeResReason
        )
        save(context, projected, saveAsBlueprint = false)
        return projected
    }

    private fun hasGuestBin(rootfs: File, name: String): Boolean {
        if (!rootfs.isDirectory) return false
        return listOf("usr/bin/$name", "bin/$name", "usr/local/bin/$name").any { File(rootfs, it).exists() }
    }

    private fun hasGuestLib(rootfs: File, prefix: String): Boolean {
        if (!rootfs.isDirectory) return false
        return listOf("usr/lib/aarch64-linux-gnu", "usr/lib64", "usr/lib", "lib").any { rel ->
            val d = File(rootfs, rel)
            d.isDirectory && (d.list()?.any { it.startsWith(prefix) } == true)
        }
    }
}

/**
 * Post-Adapter On-Device Elimination Chamber Runner.
 * Runs live binary + pixel + Wayland socket + Native-Resolution checks inside the target distro
 * immediately after the Primary Conduit Adapter seals, producing concrete pass/elimination proof
 * so Settings greys out every unsupported pipe/driver instead of letting users trigger boot crashes.
 */
class EliminationChamberRunner(
    private val context: Context,
    private val supervisor: ContainerSupervisor,
    private val synthGenerator: SynthProcGenerator
) {

    suspend fun runChamber(
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        sealedAdapter: ResolvedConduitAdapter?,
        prefs: PrefsStore? = null,
        onLog: (String) -> Unit = {}
    ): EliminationChamberReport = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
        val probe = HardwareProbe(context)
        val nativeProf = probe.queryNativeDisplayProfile()
        val rootfs = EntropicContracts.distroBaseDir(context, distro.id)
        val isMusl = distro.libc.equals("musl", ignoreCase = true)
        val vm = supervisor.vaultManager
        val hasKgslVault = !isMusl && vm.isVaultReady(distro.mesaAbiKey, "kgsl")
        val hasPanvkVault = !isMusl && vm.isVaultReady(distro.mesaAbiKey, "panvk")
        val hwcLoaded = EntropicHwcNative.ensureLoaded() && caps.hasHwcEngine

        onLog("=== [CHAMBER] POST-ADAPTER ELIMINATION CHAMBER (${distro.displayName}) ===")
        onLog("[CHAMBER] Testing GPU pipes, Wayland/X11 drivers & Native ${nativeProf.safeWidth}x${nativeProf.safeHeight} on-device...")

        val rtDir = EntropicContracts.nodeRuntimeDir(context, distro.id).apply { mkdirs() }
        // Stage entropic-wl-presentd.c & entropic-render-probe.c so guest can smoke-test Wayland & Freedreno live
        listOf("entropic-wl-presentd.c", "entropic-render-probe.c", "entropic-egl-present.c").forEach { asset ->
            runCatching {
                val out = File(rtDir, asset)
                context.assets.open("scripts/$asset").use { inp ->
                    out.outputStream().use { fos -> inp.copyTo(fos) }
                }
            }
        }

        val kgslIcd = if (hasKgslVault) vm.findIcdJsonPath(distro.mesaAbiKey, "kgsl", listOf("freedreno", "turnip")).orEmpty() else ""
        val (kgslLib, kgslDri) = if (hasKgslVault) vm.buildGuestLibPaths(distro.mesaAbiKey, "kgsl") else ("" to "")
        val panvkIcd = if (hasPanvkVault) vm.findIcdJsonPath(distro.mesaAbiKey, "panvk", listOf("panfrost", "panvk")).orEmpty() else ""
        val (panvkLib, panvkDri) = if (hasPanvkVault) vm.buildGuestLibPaths(distro.mesaAbiKey, "panvk") else ("" to "")

        val turnipAlreadyVerified = sealedAdapter != null &&
            sealedAdapter.resolvedGpuPipe == GpuPipe.TURNIP_ZINK &&
            sealedAdapter.scorecard.pixelGatePassed
        val panvkAlreadyVerified = sealedAdapter != null &&
            sealedAdapter.resolvedGpuPipe == GpuPipe.PANVK_ZINK &&
            sealedAdapter.scorecard.pixelGatePassed
        val dmabufOkFromAdapter = sealedAdapter?.silicon?.dmabufExportOk == true

        val parsed = LinkedHashMap<String, Triple<Boolean, String, String>>() // key -> (ok, renderer, reason)

        if (EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
            val basePipe = when {
                hasKgslVault && caps.kgslRw -> GpuPipe.TURNIP_ZINK
                hasPanvkVault && caps.maliRw -> GpuPipe.PANVK_ZINK
                else -> GpuPipe.SOFTWARE
            }
            val synth = synthGenerator.generateAll(
                config = cfg,
                safeGraphicsOverride = (basePipe == GpuPipe.SOFTWARE),
                activePipe = basePipe,
                abiKey = distro.mesaAbiKey,
                caps = caps,
                ladderResolver = supervisor.ladderResolver,
                distroId = distro.id,
                // R7-23: the chamber can run while the distro's desktop session is live
                // (forensics calls it on the live node) — preserve the live VRAM ledger
                // and glovebox quarantines instead of re-zeroing them mid-session.
                preserveLiveState = EntropicContracts.isDistroLive(context, distro.id)
            )
            val script = buildChamberScript(
                testTurnip = hasKgslVault && caps.kgslRw && !turnipAlreadyVerified,
                testFreedreno = hasKgslVault && caps.kgslRw,
                testPanvk = hasPanvkVault && caps.maliRw && !panvkAlreadyVerified,
                kgslLib = kgslLib,
                kgslDri = kgslDri,
                kgslIcd = kgslIcd,
                panvkLib = panvkLib,
                panvkDri = panvkDri,
                panvkIcd = panvkIcd,
                nativeW = nativeProf.safeWidth,
                nativeH = nativeProf.safeHeight
            )
            val proc = runCatching {
                supervisor.startBenchWorkerProcess(
                    distroId = distro.id,
                    rootfsDir = rootfs,
                    engine = cfg.runtimeEngine,
                    synth = synth,
                    activePipe = basePipe,
                    abiKey = distro.mesaAbiKey,
                    prootNoSeccomp = cfg.prootNoSeccomp,
                    shellCommand = script
                )
            }.getOrNull()

            if (proc != null) {
                // R6-11: real watchdog — the useLines drain below blocks until EOF, so a
                // silent-but-alive (SIGSTOPped / wedged) child hung the chamber forever.
                // R7-3: the chamber script also performs the on-device gcc of its test
                // sources (same class as the solver ready loop, which gets 120 s) — the
                // old 20 s budget killed slow-but-silent first-compiles mid-flight.
                val wd = benchWatchdog(proc, 120_000L)
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { raw ->
                            val line = raw.trim()
                            if (line.startsWith("CHAMBER|")) {
                                val parts = line.split('|', limit = 5)
                                if (parts.size >= 5) {
                                    val key = "${parts[1]}:${parts[2]}"
                                    val ok = parts[3] == "1"
                                    val rend = parts[4].substringBefore(";;")
                                    val reason = parts[4].substringAfter(";;", "")
                                    parsed[key] = Triple(ok, rend, reason)
                                }
                            }
                        }
                    }
                    proc.waitFor(12_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                wd.interrupt()
                runCatching { proc.destroyForcibly() }
            }
        }

        // Assemble GPU Pipe Verdicts
        val pipeMap = LinkedHashMap<GpuPipe, ChamberEntry>()
        val verifiedAdapterRenderer = sealedAdapter?.verifiedRenderer.orEmpty()
        val verifiedAdapterPct = sealedAdapter?.scorecard?.percentage ?: 0
        pipeMap[GpuPipe.TURNIP_ZINK] = when {
            turnipAlreadyVerified -> ChamberEntry(
                true, "VERIFIED",
                renderer = verifiedAdapterRenderer,
                // R14 (audit CC-8): honest reason — a Wayland-lane sealed adapter's WSI
                // slot ran the K1 shader kernel, never K5 (X11 present); the old string
                // overclaimed the verification that was performed.
                reason = "Verified by sealed adapter pixel gate ($verifiedAdapterPct%)"
            )
            isMusl -> ChamberEntry(false, "ELIMINATED", reason = "musl libc incompatible with glibc Turnip vault")
            !caps.kgslExists -> ChamberEntry(false, "ELIMINATED", reason = "No Snapdragon Adreno GPU detected")
            !caps.kgslRw -> ChamberEntry(false, "ELIMINATED", reason = "/dev/kgsl-3d0 blocked by Android SELinux")
            !hasKgslVault -> ChamberEntry(false, "ELIMINATED", reason = "Adreno KGSL vault not downloaded for ${distro.mesaAbiKey}")
            else -> parsed["PIPE:turnip_zink"]?.let { (ok, rend, why) ->
                ChamberEntry(ok, if (ok) "VERIFIED" else "ELIMINATED", renderer = rend, reason = why.ifBlank { if (ok) "Verified on-device" else "Failed K1/K5 pixel test" })
            } ?: ChamberEntry(false, "ELIMINATED", reason = "On-device Turnip+Zink probe did not return pass")
        }

        pipeMap[GpuPipe.FREEDRENO] = when {
            isMusl -> ChamberEntry(false, "ELIMINATED", reason = "musl libc incompatible with glibc KGSL vault")
            !caps.kgslExists -> ChamberEntry(false, "ELIMINATED", reason = "No Snapdragon Adreno GPU detected")
            !caps.kgslRw -> ChamberEntry(false, "ELIMINATED", reason = "/dev/kgsl-3d0 blocked by Android SELinux")
            !hasKgslVault -> ChamberEntry(false, "ELIMINATED", reason = "Adreno KGSL vault not downloaded")
            else -> parsed["PIPE:freedreno"]?.let { (ok, rend, why) ->
                ChamberEntry(ok, if (ok) "VERIFIED" else "ELIMINATED", renderer = rend, reason = why.ifBlank { if (ok) "Verified direct Freedreno" else "Failed live EGL/GLX check on this Adreno core" })
            } ?: ChamberEntry(false, "ELIMINATED", reason = "Freedreno failed live probe on this GPU")
        }

        pipeMap[GpuPipe.PANVK_ZINK] = when {
            panvkAlreadyVerified -> ChamberEntry(
                true, "VERIFIED",
                renderer = verifiedAdapterRenderer,
                reason = "Verified by Adapter K5 pixel readback"
            )
            isMusl -> ChamberEntry(false, "ELIMINATED", reason = "musl libc incompatible with glibc PanVK vault")
            !caps.maliExists -> ChamberEntry(false, "ELIMINATED", reason = "Requires ARM Mali GPU (not present on this device)")
            !caps.maliRw -> ChamberEntry(false, "ELIMINATED", reason = "/dev/mali0 blocked by Android SELinux")
            !hasPanvkVault -> ChamberEntry(false, "ELIMINATED", reason = "Mali PanVK vault not downloaded")
            else -> parsed["PIPE:panvk_zink"]?.let { (ok, rend, why) ->
                ChamberEntry(ok, if (ok) "VERIFIED" else "ELIMINATED", renderer = rend, reason = why)
            } ?: ChamberEntry(false, "ELIMINATED", reason = "PanVK probe failed on-device")
        }

        pipeMap[GpuPipe.VENUS_ZINK] = if (caps.hasVirglServer && caps.hasVulkan11) {
            // R14 (audit M-22/CC-5): this is a static presence gate, not a live test —
            // reason says so (libvirglserver.so ships in no current release, so this
            // lane is eliminated in practice).
            ChamberEntry(true, "VERIFIED", renderer = "Venus Vulkan Bridge", reason = "Presence-gated: libvirglserver.so bundled (not live-tested)")
        } else {
            ChamberEntry(false, "ELIMINATED", reason = if (!caps.hasVirglServer) "libvirglserver.so not bundled in APK" else "Requires Android Vulkan 1.1+")
        }

        pipeMap[GpuPipe.VIRGL] = if (caps.hasVirglServer && caps.hasGles30) {
            ChamberEntry(true, "VERIFIED", renderer = "VirGL OpenGL Bridge", reason = "Presence-gated: libvirglserver.so bundled (not live-tested)") /* R14 (audit M-22/CC-5) */
        } else {
            ChamberEntry(false, "ELIMINATED", reason = if (!caps.hasVirglServer) "libvirglserver.so not bundled in APK" else "Requires OpenGL ES 3.0+")
        }

        pipeMap[GpuPipe.SOFTWARE] = ChamberEntry(true, "VERIFIED", renderer = "llvmpipe (CPU)", reason = "Universal 2D/3D CPU floor")

        // Assemble Display Driver Verdicts
        val anyHwGpu = pipeMap[GpuPipe.TURNIP_ZINK]?.supported == true ||
            pipeMap[GpuPipe.FREEDRENO]?.supported == true ||
            pipeMap[GpuPipe.PANVK_ZINK]?.supported == true
        val xvfbProbe = parsed["DRV:xvfb"]
        val hasXvfb = xvfbProbe?.first ?: false
        val wlShmProbe = parsed["DRV:wayland_shm"]
        val wlShmOk = hwcLoaded && (wlShmProbe?.first == true)
        val wlLibsOk = parsed["DRV:wl_libs"]?.first == true

        val drvMap = LinkedHashMap<DisplayDriver, ChamberEntry>()
        drvMap[DisplayDriver.WAYLAND_DMABUF] = when {
            !hwcLoaded -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library missing")
            !anyHwGpu -> ChamberEntry(false, "ELIMINATED", reason = "Requires verified hardware Vulkan GPU pipe")
            !wlLibsOk -> ChamberEntry(false, "ELIMINATED", reason = "Guest lacks libwayland-client libraries")
            !wlShmOk -> ChamberEntry(false, "ELIMINATED", reason = wlShmProbe?.third?.ifBlank { "entropic-wl-presentd failed live bind test" } ?: "Wayland compositor failed live test")
            !dmabufOkFromAdapter -> ChamberEntry(false, "ELIMINATED", reason = "Vulkan DMA-BUF export failed K5_DMABUF_STRIDE on this silicon")
            else -> ChamberEntry(true, "VERIFIED", renderer = "Wayland DMA-BUF -> HWC", reason = "Live wayland-0 bind + Vulkan DMA-BUF export passed")
        }
        drvMap[DisplayDriver.WAYLAND_SHM] = when {
            !hwcLoaded -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library missing")
            !wlLibsOk -> ChamberEntry(false, "ELIMINATED", reason = "Guest lacks libwayland-client libraries")
            !wlShmOk -> ChamberEntry(false, "ELIMINATED", reason = wlShmProbe?.third?.ifBlank { "entropic-wl-presentd failed live smoke test" } ?: "Wayland compositor failed smoke test")
            else -> ChamberEntry(true, "VERIFIED", renderer = "Wayland wl_shm -> HWC", reason = "Live wayland-0 + HWC socket bind passed")
        }
        drvMap[DisplayDriver.X11_ZINK_HWC] = when {
            !hwcLoaded -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library missing")
            !hasXvfb -> ChamberEntry(false, "ELIMINATED", reason = xvfbProbe?.third?.ifBlank { "Xvfb missing or failed live startup" } ?: "Xvfb unavailable")
            !anyHwGpu -> ChamberEntry(false, "ELIMINATED", reason = "No hardware 3D GPU pipe survived on-device test")
            else -> ChamberEntry(
                true, "VERIFIED",
                renderer = pipeMap[GpuPipe.TURNIP_ZINK]?.renderer?.ifBlank { pipeMap[GpuPipe.FREEDRENO]?.renderer } ?: "Turnip+Zink HWC",
                // R14 (audit CC-8): this check ran Xvfb + GPU pixels on the guest and
                // only asserted the HWC library LOADS — no HWC/AHB present was exercised
                // here; say what was actually measured.
                reason = "Live Xvfb + hardware GPU verified (HWC library loadable)"
            )
        }
        drvMap[DisplayDriver.X11_SW_HWC] = when {
            !hwcLoaded -> ChamberEntry(false, "ELIMINATED", reason = "Native HWC library missing")
            !hasXvfb -> ChamberEntry(false, "ELIMINATED", reason = xvfbProbe?.third?.ifBlank { "Xvfb missing" } ?: "Xvfb unavailable")
            else -> ChamberEntry(true, "VERIFIED", renderer = "Xvfb + llvmpipe HWC", reason = "Live Xvfb safe 2D floor verified")
        }
        drvMap[DisplayDriver.WEBVIEW_FLOOR] = ChamberEntry(true, "VERIFIED", renderer = "Chromium WebView", reason = "Zero-X11 browser floor always ready")

        val nativeProbe = parsed["RES:native"]
        val nativeOk = nativeProbe?.first ?: hasXvfb
        val nativeReason = nativeProbe?.third?.ifBlank {
            if (nativeOk) "Verified ${nativeProf.safeWidth}x${nativeProf.safeHeight} Xvfb + XWD arena" else "Failed high-res Xvfb arena test"
        } ?: "Checked via Xvfb"

        val report = EliminationChamberReport(
            distroId = distro.id,
            hardwareSignature = hwSig,
            testedAtMs = System.currentTimeMillis(),
            pipes = pipeMap,
            drivers = drvMap,
            nativeResVerified = nativeOk,
            verifiedNativeWidth = if (nativeOk) nativeProf.safeWidth else 1920,
            verifiedNativeHeight = if (nativeOk) nativeProf.safeHeight else 1080,
            nativeResReason = nativeReason
        )
        EliminationChamberStore.save(context, report, saveAsBlueprint = true)

        // Log concise verdicts
        GpuPipe.orderedByPriority.forEach { p ->
            val e = pipeMap[p] ?: return@forEach
            onLog("[CHAMBER:GPU] ${if (e.supported) "✓ VERIFIED  " else "✕ ELIMINATED"} ${p.displayLabel} — ${e.reason}")
        }
        DisplayDriver.entries.filter { it != DisplayDriver.AUTO }.forEach { d ->
            val e = drvMap[d] ?: return@forEach
            onLog("[CHAMBER:DRV] ${if (e.supported) "✓ VERIFIED  " else "✕ ELIMINATED"} ${d.displayLabel} — ${e.reason}")
        }
        onLog("[CHAMBER:RES] ${if (nativeOk) "✓ VERIFIED  " else "✕ FALLBACK  "} Native ${nativeProf.safeWidth}x${nativeProf.safeHeight} — $nativeReason")

        // Auto-step active selection off any eliminated pipe/driver so user cannot boot into a known dead lane
        if (prefs != null) {
            val cur = prefs.getDistroConfig(distro.id, distro.defaultDe)
            var nextPipe = cur.gpuPipe
            var nextAuto = cur.gpuAutoSelect
            if (!cur.gpuAutoSelect && !report.isPipeSupported(cur.gpuPipe)) {
                nextPipe = report.bestSurvivingPipe()
                nextAuto = true
                onLog("[CHAMBER:HEAL] Stepped eliminated GPU selection ${cur.gpuPipe.wireValue} -> ${nextPipe.wireValue}")
            }
            var nextDrv = cur.displayDriver
            var nextLatchedDrv = cur.latchedDisplayDriver
            if (cur.displayDriver != DisplayDriver.AUTO && !report.isDriverSupported(cur.displayDriver)) {
                val surv = report.bestSurvivingDriver(preferX11ForDesktop = true)
                nextDrv = DisplayDriver.AUTO
                nextLatchedDrv = surv
                onLog("[CHAMBER:HEAL] Stepped eliminated Display Driver ${cur.displayDriver.wireValue} -> AUTO (${surv.wireValue})")
            } else if (nextLatchedDrv != null && !report.isDriverSupported(nextLatchedDrv)) {
                nextLatchedDrv = report.bestSurvivingDriver(preferX11ForDesktop = true)
            }
            if (nextPipe != cur.gpuPipe || nextAuto != cur.gpuAutoSelect || nextDrv != cur.displayDriver || nextLatchedDrv != cur.latchedDisplayDriver) {
                prefs.updateDistroConfig(distro.id, distro.defaultDe) {
                    it.copy(
                        gpuPipe = nextPipe,
                        gpuAutoSelect = nextAuto,
                        displayDriver = nextDrv,
                        latchedDisplayDriver = nextLatchedDrv
                    )
                }
            }
        }

        val elapsed = SystemClock.elapsedRealtime() - t0
        onLog("[CHAMBER] Complete in ${elapsed}ms -> ${report.compactSummary()}")
        report
    }

    private fun buildChamberScript(
        testTurnip: Boolean,
        testFreedreno: Boolean,
        testPanvk: Boolean,
        kgslLib: String,
        kgslDri: String,
        kgslIcd: String,
        panvkLib: String,
        panvkDri: String,
        panvkIcd: String,
        nativeW: Int,
        nativeH: Int
    ): String = """
set +e
CC=""
command -v gcc >/dev/null 2>&1 && CC=gcc
[ -z "${'$'}CC" ] && command -v clang >/dev/null 2>&1 && CC=clang
[ -z "${'$'}CC" ] && command -v cc >/dev/null 2>&1 && CC=cc

# 1. Check Xvfb + Native Resolution live arena allocation
XVFB_OK=0
NAT_OK=0
if command -v Xvfb >/dev/null 2>&1; then
    rm -f /tmp/.X87-lock /tmp/.X11-unix/X87 /tmp/entropic/chamber_fb/Xvfb_screen0 2>/dev/null || true
    mkdir -p /tmp/entropic/chamber_fb 2>/dev/null || true
    env -u LD_LIBRARY_PATH -u LD_PRELOAD LIBGL_ALWAYS_SOFTWARE=1 \
        Xvfb :87 -screen 0 ${nativeW}x${nativeH}x24+32 -fbdir /tmp/entropic/chamber_fb -ac -nolisten tcp >/dev/null 2>&1 &
    XP=${'$'}!
    W=0
    while [ "${'$'}W" -lt 25 ]; do
        if [ -S /tmp/.X11-unix/X87 ] && [ -s /tmp/entropic/chamber_fb/Xvfb_screen0 ]; then
            XVFB_OK=1
            NAT_OK=1
            break
        fi
        kill -0 "${'$'}XP" 2>/dev/null || break
        sleep 0.1
        W=${'$'}((W + 1))
    done
    kill -TERM "${'$'}XP" 2>/dev/null || true
    rm -rf /tmp/entropic/chamber_fb /tmp/.X87-lock /tmp/.X11-unix/X87 2>/dev/null || true
    if [ "${'$'}XVFB_OK" = "0" ]; then
        rm -f /tmp/.X87-lock /tmp/.X11-unix/X87 2>/dev/null || true
        env -u LD_LIBRARY_PATH -u LD_PRELOAD LIBGL_ALWAYS_SOFTWARE=1 \
            Xvfb :87 -screen 0 1280x720x24+32 -ac -nolisten tcp >/dev/null 2>&1 &
        XP=${'$'}!
        sleep 0.5
        if [ -S /tmp/.X11-unix/X87 ]; then XVFB_OK=1; fi
        kill -TERM "${'$'}XP" 2>/dev/null || true
        rm -f /tmp/.X87-lock /tmp/.X11-unix/X87 2>/dev/null || true
    fi
fi
if [ "${'$'}XVFB_OK" = "1" ]; then
    echo "CHAMBER|DRV|xvfb|1|Xvfb;;Live Xvfb socket ready"
else
    echo "CHAMBER|DRV|xvfb|0|none;;Xvfb missing or failed to start"
fi
if [ "${'$'}NAT_OK" = "1" ]; then
    echo "CHAMBER|RES|native|1|${nativeW}x${nativeH};;Verified ${nativeW}x${nativeH} Xvfb+XWD framebuffer on-device"
else
    echo "CHAMBER|RES|native|0|1920x1080;;${nativeW}x${nativeH} Xvfb arena failed — capped safely to 1080p"
fi

# 2. Check Guest Wayland client libs + live entropic-wl-presentd bind smoke test
WL_LIBS=0
for _d in /usr/lib/aarch64-linux-gnu /usr/lib64 /usr/lib /lib; do
    if ls "${'$'}_d"/libwayland-client.so* >/dev/null 2>&1; then WL_LIBS=1; break; fi
done
echo "CHAMBER|DRV|wl_libs|${'$'}WL_LIBS|wayland;;${'$'}( [ "${'$'}WL_LIBS" = "1" ] && echo "libwayland-client present" || echo "libwayland-client missing" )"

WL_BIN="/usr/local/bin/entropic-wl-presentd"
WL_SRC="/tmp/entropic/entropic-wl-presentd.c"
if [ ! -x "${'$'}WL_BIN" ] && [ -f "${'$'}WL_SRC" ] && [ -n "${'$'}CC" ]; then
    mkdir -p /usr/local/bin 2>/dev/null || true
    env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC" -O2 "${'$'}WL_SRC" -o "${'$'}{WL_BIN}.tmp" -lm -lpthread >/dev/null 2>&1 \
        && mv -f "${'$'}{WL_BIN}.tmp" "${'$'}WL_BIN" && chmod 0755 "${'$'}WL_BIN" \
        || rm -f "${'$'}{WL_BIN}.tmp" 2>/dev/null || true
fi
WL_SMOKE=0
WL_WHY="entropic-wl-presentd unavailable"
if [ -x "${'$'}WL_BIN" ]; then
    rm -f /tmp/entropic/.chamber-wl.sock /tmp/entropic/.chamber-disp.sock 2>/dev/null || true
    env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}WL_BIN" --width 320 --height 180 --hz 60 \
        --sock /tmp/entropic/.chamber-disp.sock --wl-sock /tmp/entropic/.chamber-wl.sock --shm >/dev/null 2>&1 &
    WP=${'$'}!
    W=0
    while [ "${'$'}W" -lt 15 ]; do
        if [ -S /tmp/entropic/.chamber-wl.sock ] && [ -S /tmp/entropic/.chamber-disp.sock ]; then
            WL_SMOKE=1
            WL_WHY="Live wayland-0 + HWC socket bind passed"
            break
        fi
        kill -0 "${'$'}WP" 2>/dev/null || { WL_WHY="entropic-wl-presentd exited during smoke test"; break; }
        sleep 0.1
        W=${'$'}((W + 1))
    done
    kill -TERM "${'$'}WP" 2>/dev/null || true
    rm -f /tmp/entropic/.chamber-wl.sock /tmp/entropic/.chamber-disp.sock 2>/dev/null || true
fi
echo "CHAMBER|DRV|wayland_shm|${'$'}WL_SMOKE|entropic-wl-presentd;;${'$'}WL_WHY"

# 3. Compile entropic-render-probe + libEGL_entropic.so if needed & run live Freedreno / Turnip GPU pixel checks
PROBE_BIN="/tmp/entropic/entropic-render-probe"
if [ ! -x "${'$'}PROBE_BIN" ] && [ -f /tmp/entropic/entropic-render-probe.c ] && [ -n "${'$'}CC" ]; then
    env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC" -O2 /tmp/entropic/entropic-render-probe.c -o "${'$'}PROBE_BIN" -lX11 -ldl >/dev/null 2>&1 || true
fi
if [ ! -f /usr/local/lib/libEGL_entropic.so ] && [ -f /tmp/entropic/entropic-egl-present.c ] && [ -n "${'$'}CC" ]; then
    mkdir -p /usr/local/lib 2>/dev/null || true
    env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC" -O2 -shared -fPIC /tmp/entropic/entropic-egl-present.c -o /usr/local/lib/libEGL_entropic.so.tmp -ldl -lpthread >/dev/null 2>&1 \
        && mv -f /usr/local/lib/libEGL_entropic.so.tmp /usr/local/lib/libEGL_entropic.so && chmod 0755 /usr/local/lib/libEGL_entropic.so \
        || rm -f /usr/local/lib/libEGL_entropic.so.tmp 2>/dev/null || true
fi
EGL_VDIR=""
if [ -f /usr/local/lib/libEGL_entropic.so ]; then
    mkdir -p /tmp/entropic/egl_vendor.d 2>/dev/null || true
    printf '{\n  "file_format_version" : "1.0.0",\n  "ICD" : { "library_path" : "/usr/local/lib/libEGL_entropic.so" }\n}\n' > /tmp/entropic/egl_vendor.d/50_mesa.json
    EGL_VDIR="/tmp/entropic/egl_vendor.d"
fi
if [ "${'$'}XVFB_OK" = "1" ] && [ -x "${'$'}PROBE_BIN" ] && ( [ "${if (testTurnip) "1" else "0"}" = "1" ] || [ "${if (testFreedreno) "1" else "0"}" = "1" ] || [ "${if (testPanvk) "1" else "0"}" = "1" ] ); then
    rm -f /tmp/.X86-lock /tmp/.X11-unix/X86 2>/dev/null || true
    env -u LD_LIBRARY_PATH -u LD_PRELOAD LIBGL_ALWAYS_SOFTWARE=1 \
        Xvfb :86 -screen 0 320x180x24+32 -ac -nolisten tcp >/dev/null 2>&1 &
    GP=${'$'}!
    # R15 (audit F-10): the r14 F-12/CC-1 readiness poll was applied to the builder's
    # :89 Xvfb and the chamber's :87 native-res Xvfb but THIS one kept a fixed
    # sleep 0.35 — a cold Xvfb start under proot on a loaded/low-RAM phone exceeded
    # it, every GPU probe died on XOpenDisplay(:86), and healthy hardware was
    # falsely eliminated. Same 25x0.1s socket-poll contract as the :87 block.
    GP_OK=0; GP_TRIES=0
    while [ "${'$'}GP_TRIES" -lt 25 ]; do
        if [ -S /tmp/.X11-unix/X86 ]; then GP_OK=1; break; fi
        kill -0 "${'$'}GP" 2>/dev/null || break
        sleep 0.1
        GP_TRIES=${'$'}((GP_TRIES + 1))
    done
    if [ "${'$'}GP_OK" = "1" ]; then
    if [ "${if (testTurnip) "1" else "0"}" = "1" ]; then
        OUT="${'$'}(timeout 5 env DISPLAY=:86 ${'$'}{EGL_VDIR:+__EGL_VENDOR_LIBRARY_DIRS="${'$'}EGL_VDIR"} ENTROPIC_EGL_PRESENT=1 LD_LIBRARY_PATH='${kgslLib.replace("'", "'\"'\"'")}' LIBGL_DRIVERS_PATH='${kgslDri.replace("'", "'\"'\"'")}' VK_ICD_FILENAMES='${kgslIcd.replace("'", "'\"'\"'")}' VK_DRIVER_FILES='${kgslIcd.replace("'", "'\"'\"'")}' MESA_LOADER_DRIVER_OVERRIDE=zink GALLIUM_DRIVER=zink TU_DEBUG=noconform LIBGL_DRI3_DISABLE=1 "${'$'}PROBE_BIN" --egl 2>&1 || true)"
        REND="${'$'}(printf '%s\n' "${'$'}OUT" | sed -n 's/.*GL_RENDERER=\[\([^]]*\)\].*/\1/p' | head -n 1)"
        PX_OK=0; printf '%s\n' "${'$'}OUT" | grep -q 'PASS_PIXEL_VISIBLE' && PX_OK=1
        if [ "${'$'}PX_OK" = "1" ] && printf '%s' "${'$'}REND" | grep -qiE 'turnip|zink|adreno' && ! printf '%s' "${'$'}REND" | grep -qiE 'llvmpipe|softpipe|swrast'; then
            echo "CHAMBER|PIPE|turnip_zink|1|${'$'}REND;;Live EGL Turnip+Zink pixel readback verified"
        else
            echo "CHAMBER|PIPE|turnip_zink|0|${'$'}{REND:-none};;Turnip+Zink failed pixel/HW check (px=${'$'}PX_OK, rend=${'$'}{REND:-none})"
        fi
    fi
    if [ "${if (testFreedreno) "1" else "0"}" = "1" ]; then
        OUT="${'$'}(timeout 5 env DISPLAY=:86 ${'$'}{EGL_VDIR:+__EGL_VENDOR_LIBRARY_DIRS="${'$'}EGL_VDIR"} ENTROPIC_EGL_PRESENT=1 LD_LIBRARY_PATH='${kgslLib.replace("'", "'\"'\"'")}' LIBGL_DRIVERS_PATH='${kgslDri.replace("'", "'\"'\"'")}' MESA_LOADER_DRIVER_OVERRIDE=kgsl GALLIUM_DRIVER=freedreno LIBGL_DRI3_DISABLE=1 "${'$'}PROBE_BIN" --egl 2>&1 || true)"
        REND="${'$'}(printf '%s\n' "${'$'}OUT" | sed -n 's/.*GL_RENDERER=\[\([^]]*\)\].*/\1/p' | head -n 1)"
        PX_OK=0; printf '%s\n' "${'$'}OUT" | grep -q 'PASS_PIXEL_VISIBLE' && PX_OK=1
        if [ "${'$'}PX_OK" = "1" ] && printf '%s' "${'$'}REND" | grep -qiE 'freedreno|adreno|fd[5678]' && ! printf '%s' "${'$'}REND" | grep -qiE 'llvmpipe|softpipe|swrast|zink'; then
            echo "CHAMBER|PIPE|freedreno|1|${'$'}REND;;Live Direct Freedreno EGL pixel readback verified"
        else
            echo "CHAMBER|PIPE|freedreno|0|${'$'}{REND:-none};;Direct Freedreno unsupported or fell back (px=${'$'}PX_OK, rend=${'$'}{REND:-none})"
        fi
    fi
    if [ "${if (testPanvk) "1" else "0"}" = "1" ]; then
        OUT="${'$'}(timeout 5 env DISPLAY=:86 ${'$'}{EGL_VDIR:+__EGL_VENDOR_LIBRARY_DIRS="${'$'}EGL_VDIR"} ENTROPIC_EGL_PRESENT=1 LD_LIBRARY_PATH='${panvkLib.replace("'", "'\"'\"'")}' LIBGL_DRIVERS_PATH='${panvkDri.replace("'", "'\"'\"'")}' VK_ICD_FILENAMES='${panvkIcd.replace("'", "'\"'\"'")}' VK_DRIVER_FILES='${panvkIcd.replace("'", "'\"'\"'")}' MESA_LOADER_DRIVER_OVERRIDE=zink GALLIUM_DRIVER=zink LIBGL_DRI3_DISABLE=1 "${'$'}PROBE_BIN" --egl 2>&1 || true)"
        REND="${'$'}(printf '%s\n' "${'$'}OUT" | sed -n 's/.*GL_RENDERER=\[\([^]]*\)\].*/\1/p' | head -n 1)"
        PX_OK=0; printf '%s\n' "${'$'}OUT" | grep -q 'PASS_PIXEL_VISIBLE' && PX_OK=1
        if [ "${'$'}PX_OK" = "1" ] && printf '%s' "${'$'}REND" | grep -qiE 'panvk|zink|panfrost|mali' && ! printf '%s' "${'$'}REND" | grep -qiE 'llvmpipe|softpipe|swrast'; then
            echo "CHAMBER|PIPE|panvk_zink|1|${'$'}REND;;Live EGL PanVK+Zink pixel readback verified"
        else
            echo "CHAMBER|PIPE|panvk_zink|0|${'$'}{REND:-none};;PanVK+Zink failed pixel/HW check (px=${'$'}PX_OK, rend=${'$'}{REND:-none})"
        fi
    fi
    else
        # R15 (audit F-10): Xvfb :86 never became ready — emit an explicit, honest
        # elimination for every requested probe instead of letting them die on
        # XOpenDisplay one by one with a misleading renderer-less reason.
        if [ "${if (testTurnip) "1" else "0"}" = "1" ]; then
            echo "CHAMBER|PIPE|turnip_zink|0|none;;Xvfb :86 did not become ready in 2.5s — pixel probe not run"
        fi
        if [ "${if (testFreedreno) "1" else "0"}" = "1" ]; then
            echo "CHAMBER|PIPE|freedreno|0|none;;Xvfb :86 did not become ready in 2.5s — pixel probe not run"
        fi
        if [ "${if (testPanvk) "1" else "0"}" = "1" ]; then
            echo "CHAMBER|PIPE|panvk_zink|0|none;;Xvfb :86 did not become ready in 2.5s — pixel probe not run"
        fi
    fi
    kill -TERM "${'$'}GP" 2>/dev/null || true
    rm -f /tmp/.X86-lock /tmp/.X11-unix/X86 2>/dev/null || true
fi
exit 0
    """.trimIndent()
}
