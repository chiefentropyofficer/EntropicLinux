package com.entropic.linux.conduit

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.runtime.ContainerSupervisor
import com.entropic.linux.runtime.DeviceCaps
import com.entropic.linux.runtime.SynthProcGenerator
import com.entropic.linux.runtime.VramBudgetPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.util.Locale

data class PreviewFrameUpdate(
    val bitmap: Bitmap,
    val kernelId: String,
    val recipeId: String,
    val renderer: String,
    val latencyMs: Long,
    val crcHex: String,
    val passed: Boolean
)

data class SlotBuildUpdate(
    val slot: CtorSlot,
    val state: String, // "testing" | "passed" | "quarantined" | "backtrack" | "failed"
    val recipeId: String,
    val detail: String
)

/**
 * R6-11: a deadline checked *between* lines can never fire while readLine() blocks on a
 * silent-but-alive child (SIGSTOPped by Android's phantom killer, wedged before its own
 * alarm(3) fired). Schedule a REAL watchdog thread that kills the whole tree at the
 * budget, so the blocking read unblocks and the timeout verdict actually executes.
 * Interrupt the returned thread when the read completes normally.
 */
internal fun benchWatchdog(proc: Process, budgetMs: Long): Thread =
    Thread({
        // R9: interrupt() must CANCEL the watchdog, not accelerate the kill. The old
        // unconditional killTreeForcibly fired the instant the ready-read interrupted the
        // sleep, SIGKILLing the worker tree the solver still needs for K1..K5 probes
        // (every live-probed build then failed with "worker pipe broken").
        val timedOut = runCatching { Thread.sleep(budgetMs) }.isSuccess
        if (timedOut) {
            runCatching { com.entropic.linux.runtime.HostProcessTree.killTreeForcibly(proc) }
        }
    }, "entropic-bench-watchdog").apply {
        isDaemon = true
        start()
    }

data class BuilderCallbacks(
    val onShell: (String) -> Unit = {},
    val onSlot: (SlotBuildUpdate) -> Unit = {},
    val onPreview: (PreviewFrameUpdate) -> Unit = {}
)

data class ConflictCheckResult(
    val valid: Boolean,
    val errors: List<String>
)

data class AdapterBuildOutcome(
    val success: Boolean,
    val adapter: ResolvedConduitAdapter?,
    val summary: String,
    val logLines: List<String>
)

private data class KernelVerdict(
    val passed: Boolean,
    val signal: Int = 0,
    val latencyMs: Long = 0L,
    val crcHex: String = "0x00000000",
    val msaa4: Boolean = false,
    val dmabufOk: Boolean = false,
    val pitchAlign: Int = 256,
    val previewReady: Boolean = false,
    val renderer: String = "",
    val version: String = "",
    val reason: String = ""
)

/**
 * Reductionist 9-Slot Constraint-Propagating Conduit Compiler & Recursive Auto-Builder.
 *
 * Uses one persistent `entropic-cube-bench` guest worker (1 ms fork()+execv() per test) to:
 *   1. Extract Tier P1 + P2 + P3 physical SiliconVector (zero marketing chip tables).
 *   2. Solve Slots 0..8 bottom-up with localized backtracking and Bi-Directional Glovebox rotation.
 *   3. Stream real 320x180 GPU-rendered test bitmaps into the Builder UI.
 *   4. Compute Potential-vs-Actual capability score and atomically seal Primary adapter + .prev rollback.
 */
class ConduitCubeCompiler(
    private val context: Context,
    private val supervisor: ContainerSupervisor,
    private val synthGenerator: SynthProcGenerator
) {

    fun validateSelection(
        vec: SiliconVector,
        selected: Map<CtorSlot, CtorRecipe>
    ): ConflictCheckResult {
        val errors = mutableListOf<String>()
        val activeCaps = LinkedHashSet<CapToken>()
        val chosenList = mutableListOf<CtorRecipe>()

        for (slot in CtorSlot.ordered) {
            val r = selected[slot]
            if (r == null) {
                errors += "Missing constructor for ${slot.label}"
                continue
            }
            for (prev in chosenList) {
                if (r.id in prev.conflictsWith || prev.id in r.conflictsWith) {
                    errors += "Conflict: ${prev.title} ↔ ${r.title}"
                }
            }
            if (!r.requires(vec, activeCaps)) {
                errors += "Precondition unmet for ${r.title} on ${slot.shortTag}"
            }
            chosenList += r
            activeCaps += r.provides
        }
        return ConflictCheckResult(errors.isEmpty(), errors)
    }

    /** Fast read-only Tier P1 + P2 + P3 hardware probe (used by Advanced Build Workbench before edits). */
    suspend fun probeSiliconOnly(
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        onShell: (String) -> Unit = {}
    ): SiliconVector = withContext(Dispatchers.IO) {
        val rootfs = EntropicContracts.distroBaseDir(context, distro.id)
        val tier1 = buildTierP1Vector(distro, cfg, caps, rootfs)
        onShell("[PROBE:P1] ${tier1.compactSummary()}")

        if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
            onShell("[PROBE:WARN] Rootfs not ready; returning Tier P1 host vector only.")
            return@withContext tier1
        }

        val rtDir = EntropicContracts.nodeRuntimeDir(context, distro.id).apply { mkdirs() }
        stageBenchAndProxySources(rtDir)

        val probePipe = when {
            tier1.kmdBus == "kgsl" && tier1.hasKgslVault -> GpuPipe.TURNIP_ZINK
            tier1.kmdBus == "mali_kbase" && tier1.hasPanvkVault -> GpuPipe.PANVK_ZINK
            else -> GpuPipe.SOFTWARE
        }
        val synth = synthGenerator.generateAll(
            config = cfg,
            safeGraphicsOverride = (probePipe == GpuPipe.SOFTWARE),
            activePipe = probePipe,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver,
            distroId = distro.id,
            // R7-23 (R6-17's family): this path is exercised against LIVE sessions
            // (self-heal / forensics run it while the desktop node is up) — without
            // preserveLiveState the generated proc set re-zeroes vram_ledger.shm and
            // wipes cube_glovebox.shm fault quarantines mid-session.
            preserveLiveState = EntropicContracts.isDistroLive(context, distro.id)
        )

        val compileAndProbeCmd = buildString {
            append(buildCompileBenchShellSnippet())
            append("; if [ -x /usr/local/bin/entropic-cube-bench ]; then ")
            append("if [ -f /tmp/entropic/display.env ]; then . /tmp/entropic/display.env; fi; ")
            append("/usr/local/bin/entropic-cube-bench --probe-silicon; ")
            append("else echo '{\"type\":\"err\",\"reason\":\"gcc_or_bench_missing\"}'; fi")
        }

        var merged = tier1
        val probeProc = runCatching {
            supervisor.startBenchWorkerProcess(
                distroId = distro.id,
                rootfsDir = rootfs,
                engine = cfg.runtimeEngine,
                synth = synth,
                activePipe = probePipe,
                abiKey = distro.mesaAbiKey,
                prootNoSeccomp = cfg.prootNoSeccomp,
                shellCommand = compileAndProbeCmd
            )
        }.getOrNull()

        if (probeProc != null) {
            // R6-11: real watchdog (generous: includes on-device gcc of the bench source).
            val wd = benchWatchdog(probeProc, 120_000L)
            runCatching {
                BufferedReader(InputStreamReader(probeProc.inputStream)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        val trimmed = line?.trim().orEmpty()
                        if (trimmed.startsWith("{\"type\":\"silicon\"")) {
                            runCatching { JSONObject(trimmed) }.getOrNull()?.let { j ->
                                merged = merged.mergeGuestSiliconJson(j)
                                onShell("[PROBE:P2/P3] ${merged.compactSummary()}")
                                if (merged.vkName.isNotBlank()) {
                                    onShell("[PROBE:VK] ${merged.vkName} | api=${merged.vkApiHex} | max2D=${merged.vkMaxDim2d} | sg=${merged.vkSubgroupSize} | UMA=${merged.vkUmaCoherent}")
                                }
                            }
                        } else if (trimmed.isNotBlank() && !trimmed.startsWith("MESA-")) {
                            onShell("[PROBE] $trimmed")
                        }
                    }
                }
                probeProc.waitFor(4_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            wd.interrupt()
            runCatching { probeProc.destroyForcibly() }
        }
        merged
    }

    /**
     * Full bottom-up reductionist recursive Auto-Builder with live 320x180 GPU preview streaming,
     * Glovebox rotation, and atomic Primary sealing.
     */
    suspend fun solveAndBuild(
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        buildMode: String = "quick",
        pinnedByUser: Map<CtorSlot, String> = emptyMap(),
        bannedByUser: Set<String> = emptySet(),
        extraGloveboxEntries: List<GloveboxEntryRecord> = emptyList(),
        callbacks: BuilderCallbacks = BuilderCallbacks()
    ): AdapterBuildOutcome = withContext(Dispatchers.IO) {
        val logLines = mutableListOf<String>()
        fun log(msg: String) {
            logLines += msg
            callbacks.onShell(msg)
        }

        val tStart = SystemClock.elapsedRealtime()
        val solveBudgetMs = 30_000L
        log("=== ENTROPIC CONDUIT CUBE AUTO-BUILDER ($buildMode) ===")
        log("[INIT] Distro: ${distro.displayName} (${distro.id}, abi=${distro.mesaAbiKey})")

        if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
            val msg = "Distro rootfs is not installed yet."
            log("[ERR] $msg")
            return@withContext AdapterBuildOutcome(false, null, msg, logLines)
        }

        // Phase 1: Full Tier P1 + P2 + P3 silicon hardware extraction
        log("[PHASE 1] Compiling & running reductionist silicon probe (KGSL/Mali/ISA/Vulkan)...")
        var vec = probeSiliconOnly(distro, cfg, caps) { log(it) }
        val rootfs = EntropicContracts.distroBaseDir(context, distro.id)
        val rtDir = EntropicContracts.nodeRuntimeDir(context, distro.id).apply { mkdirs() }
        val previewHostFile = File(rtDir, "builder_preview.rgba")
        runCatching { previewHostFile.delete() }

        // Ensure libEGL_entropic.so and entropic-cube-bench are compiled before spawning persistent worker
        stageBenchAndProxySources(rtDir)

        val workerPipe = when {
            vec.kmdBus == "kgsl" && vec.hasKgslVault -> GpuPipe.TURNIP_ZINK
            vec.kmdBus == "mali_kbase" && vec.hasPanvkVault -> GpuPipe.PANVK_ZINK
            else -> GpuPipe.SOFTWARE
        }
        val synth = synthGenerator.generateAll(
            config = cfg,
            safeGraphicsOverride = (workerPipe == GpuPipe.SOFTWARE),
            activePipe = workerPipe,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver,
            distroId = distro.id,
            // R7-23: the UI adapter-builder path can run while this distro's desktop
            // session is live — keep the live VRAM ledger and glovebox quarantines.
            preserveLiveState = EntropicContracts.isDistroLive(context, distro.id)
        )

        // Spin up persistent fork()-isolated bench worker + ephemeral Xvfb :89 for real K5 WSI pixel proof
        val workerScript = buildString {
            append(buildCompileBenchShellSnippet())
            append("; ")
            append(buildCompileEglProxyShellSnippet())
            append("; ")
            append("XVFB_PID=\"\"; ")
            // R14 (audit CC-7): with no Xvfb the K5 WSI kernel must FAIL loudly (the
            // bench sees this flag) instead of silently degrading to an offscreen K1
            // shader pass and sealing X11 WSI recipes as "pixel-verified".
            append("export ENTROPIC_K5_REQUIRE_X11=1; ")
            append("if command -v Xvfb >/dev/null 2>&1; then ")
            append("rm -f /tmp/.X89-lock /tmp/.X11-unix/X89 2>/dev/null || true; ")
            append("env -u LD_LIBRARY_PATH -u LD_PRELOAD Xvfb :89 -screen 0 320x180x24 -ac -nolisten tcp >/dev/null 2>&1 & ")
            // R14 (audit F-12/CC-1): a fixed 250ms sleep with no readiness check — on a
            // loaded/low-RAM phone a cold Xvfb start under proot can exceed it, and every
            // K5 WSI child then died on XOpenDisplay(:89), eliminating ALL X11 WSI recipes
            // on healthy hardware ("No valid constructor combination passed mandatory
            // pixel verification"). The EliminationChamber polls its own Xvfb for up to
            // 2.5s; the builder now uses the same contract.
            append("XVFB_PID=\$!; XVFB_OK=0; XVFB_TRIES=0; while [ \$XVFB_TRIES -lt 25 ]; do if [ -S /tmp/.X11-unix/X89 ]; then XVFB_OK=1; break; fi; if ! kill -0 \$XVFB_PID 2>/dev/null; then break; fi; sleep 0.1; XVFB_TRIES=\$((XVFB_TRIES+1)); done; if [ \$XVFB_OK = 1 ]; then export DISPLAY=:89; unset ENTROPIC_K5_REQUIRE_X11; fi; ")
            append("fi; ")
            append("trap '[ -n \"\$XVFB_PID\" ] && kill -TERM \"\$XVFB_PID\" 2>/dev/null || true' EXIT INT TERM; ")
            // Scrub inherited host/synth GPU tuning env so every micro-kernel child tests ONLY its exact recipe IR
            append("unset TU_DEBUG FD_DEV_FEATURES ZINK_DESCRIPTORS ZINK_DEBUG MESA_LOADER_DRIVER_OVERRIDE ")
            append("GALLIUM_DRIVER LIBGL_ALWAYS_SOFTWARE MESA_GLTHREAD __EGL_VENDOR_LIBRARY_DIRS LD_PRELOAD ")
            append("ENABLE_ENTROPIC_VRAM ENTROPIC_EGL_PRESENT ENTROPIC_EGL_SYNC_READBACK QT_QUICK_BACKEND GDK_GL GSK_RENDERER; ")
            append("if [ -x /usr/local/bin/entropic-cube-bench ]; then ")
            append("exec /usr/local/bin/entropic-cube-bench --server /tmp/entropic/builder_preview.rgba; ")
            append("else echo '{\"type\":\"no_compiler\"}'; exit 0; fi")
        }

        val proc = runCatching {
            supervisor.startBenchWorkerProcess(
                distroId = distro.id,
                rootfsDir = rootfs,
                engine = cfg.runtimeEngine,
                synth = synth,
                activePipe = workerPipe,
                abiKey = distro.mesaAbiKey,
                prootNoSeccomp = cfg.prootNoSeccomp,
                shellCommand = workerScript
            )
        }.getOrElse { err ->
            val msg = "Failed starting bench worker: ${err.message}"
            log("[ERR] $msg")
            return@withContext AdapterBuildOutcome(false, null, msg, logLines)
        }

        val reader = BufferedReader(InputStreamReader(proc.inputStream))
        val writer = BufferedWriter(OutputStreamWriter(proc.outputStream))

        // Wait for {"type":"ready"...} or {"type":"no_compiler"}
        var ready = false
        var noCompilerOffline = false
        // R7-3: this ready loop waits for the SAME on-device gcc of the bench worker that
        // probeSiliconOnly budgets 120 s for ("generous: includes on-device gcc of the bench
        // source"). The old 25 s deadline + 30 s watchdog killed the tree mid-compile on
        // the low-RAM devices this app targets — a first compile > 30 s permanently fell
        // back to the Tier-P1 static solver (no live micro-kernel probes). Match the probe
        // path's budget; the kill behavior itself stays.
        val readyDeadline = SystemClock.elapsedRealtime() + 115_000L
        // R6-11: real watchdog — the deadline above cannot fire while readLine() blocks on
        // a silent (SIGSTOPped / wedged pre-alarm) worker.
        val readyWd = benchWatchdog(proc, 120_000L)
        log("[PHASE 2] Starting persistent fork()+execv() micro-kernel worker & Xvfb :89...")
        while (SystemClock.elapsedRealtime() < readyDeadline) {
            val line = runCatching { reader.readLine() }.getOrNull() ?: break
            val t = line.trim()
            if (t.startsWith("{\"type\":\"ready\"")) {
                ready = true
                log("[BENCH] Persistent fork()-isolated micro-kernel worker online.")
                break
            } else if (t.startsWith("{\"type\":\"no_compiler\"")) {
                noCompilerOffline = true
                log("[BENCH:WARN] Guest C compiler not installed yet; constructing static Tier-P1 adapter.")
                break
            } else if (t.isNotBlank()) {
                log("[BUILD] $t")
            }
        }
        readyWd.interrupt()
        if (!ready && !noCompilerOffline) {
            // R9-21: destroyForcibly kills only the sh wrapper — the bench script's
            // `exec` bypasses the EXIT trap, so Xvfb :89 is orphaned on every failed
            // ready handshake. Kill the whole tree.
            runCatching { com.entropic.linux.runtime.HostProcessTree.killTreeForcibly(proc) }
            noCompilerOffline = true
            log("[BENCH:WARN] Live micro-kernel worker unavailable; falling back to Tier-P1 static solver.")
        }

        // Refresh hasEglProxy now that worker compiled it if gcc was present
        if (File(rootfs, "usr/local/lib/libEGL_entropic.so").exists()) {
            vec = vec.copy(hasEglProxy = true)
        }

        var seqCounter = 0
        val verdictBySlot = LinkedHashMap<CtorSlot, KernelVerdict>()
        val chosen = arrayOfNulls<CtorRecipe>(CtorSlot.ordered.size)
        val failedIds = LinkedHashSet<String>()

        fun runKernel(kernel: ProbeKernelId, recipe: CtorRecipe, envSet: Map<String, String>, envUnset: Set<String>): KernelVerdict {
            if (kernel == ProbeKernelId.NONE || noCompilerOffline) return KernelVerdict(passed = true)
            seqCounter++
            val cmd = StringBuilder("RUN ${kernel.name} $seqCounter")
            // Prevent any pre-existing live cube_glovebox.shm from contaminating an isolated micro-kernel probe
            cmd.append(" SET:ENTROPIC_GLOVEBOX_BYPASS=1")
            envUnset.forEach { k -> cmd.append(" UNSET:").append(k) }
            envSet.forEach { (k, v) ->
                if (!v.contains(' ') && !v.contains('\n')) {
                    cmd.append(" SET:").append(k).append('=').append(v)
                } else {
                    // The bench worker's line protocol tokenizes on spaces — such values cannot be
                    // transported. Never drop them silently: the probe must be loud about it.
                    log("[BENCH:WARN] Micro-kernel env '$k' dropped (value contains whitespace/newline; line protocol cannot transport it)")
                }
            }
            // Stage glvnd egl_vendor.d dynamically for K5 hardware X11 test when proxy exists
            if (kernel == ProbeKernelId.K5_WSI_PIXEL && recipe.requireHwRendererName && vec.hasEglProxy) {
                val eglDir = File(rtDir, "egl_vendor.d").apply { mkdirs() }
                File(eglDir, "50_mesa.json").writeText(
                    "{\n  \"file_format_version\" : \"1.0.0\",\n  \"ICD\" : { \"library_path\" : \"/usr/local/lib/libEGL_entropic.so\" }\n}\n"
                )
                cmd.append(" SET:__EGL_VENDOR_LIBRARY_DIRS=/tmp/entropic/egl_vendor.d")
                cmd.append(" SET:ENTROPIC_EGL_PRESENT=1")
                if (File(rootfs, "usr/local/lib/libentropic_shm.so").exists()) {
                    cmd.append(" SET:LD_PRELOAD=/usr/local/lib/libentropic_shm.so")
                }
            }

            runCatching {
                writer.write(cmd.toString())
                writer.newLine()
                writer.flush()
            }.onFailure {
                return KernelVerdict(passed = false, reason = "worker pipe broken: ${it.message}")
            }

            var resultJson: JSONObject? = null
            // R6-11: real watchdog (deadline + grace) — a silent hung kernel gets the tree
            // killed so the timeout verdict executes instead of hanging the solver forever.
            val kernelWd = benchWatchdog(proc, 10_000L)
            val stepDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (SystemClock.elapsedRealtime() < stepDeadline) {
                val ln = runCatching { reader.readLine() }.getOrNull() ?: break
                val t = ln.trim()
                if (t.startsWith("{\"type\":\"result\"")) {
                    resultJson = runCatching { JSONObject(t) }.getOrNull()
                    break
                }
            }
            kernelWd.interrupt()
            val j = resultJson ?: return KernelVerdict(passed = false, reason = "probe timeout")
            val rawPass = j.optInt("pass", 0) != 0
            val renderer = j.optString("renderer", "")
            val isSwRenderer = renderer.contains("llvmpipe", true) ||
                renderer.contains("softpipe", true) ||
                renderer.contains("swrast", true)
            val pass = rawPass && (!recipe.requireHwRendererName || !isSwRenderer)
            val reason = when {
                pass -> ""
                rawPass && recipe.requireHwRendererName && isSwRenderer -> "Silent software fallback detected ($renderer)"
                else -> j.optString("reason", "probe failed")
            }
            val verdict = KernelVerdict(
                passed = pass,
                signal = j.optInt("signal", 0),
                latencyMs = j.optLong("ms", 0L),
                crcHex = j.optString("crc", "0x00000000"),
                msaa4 = j.optInt("msaa4", 0) != 0,
                dmabufOk = j.optInt("dmabuf_ok", 0) != 0,
                pitchAlign = j.optInt("pitch_align", 256),
                previewReady = j.optInt("preview", 0) != 0,
                renderer = renderer,
                version = j.optString("version", ""),
                reason = reason
            )
            if (verdict.previewReady && previewHostFile.isFile) {
                decodePreviewBitmap(previewHostFile)?.let { bmp ->
                    callbacks.onPreview(
                        PreviewFrameUpdate(
                            bitmap = bmp,
                            kernelId = kernel.name,
                            recipeId = recipe.id,
                            renderer = verdict.renderer.ifBlank { recipe.title },
                            latencyMs = verdict.latencyMs,
                            crcHex = verdict.crcHex,
                            passed = verdict.passed
                        )
                    )
                }
            }
            return verdict
        }

        val solveStart = SystemClock.elapsedRealtime()

        // Recursive bottom-up constraint-propagating backtracking DAG solver
        fun solve(depth: Int, activeCaps: Set<CapToken>): Boolean {
            if (depth == CtorSlot.ordered.size) return true
            if (SystemClock.elapsedRealtime() - solveStart > solveBudgetMs) {
                log("[WARN] Build time budget (${solveBudgetMs}ms) reached.")
                return false
            }

            val slot = CtorSlot.ordered[depth]
            val pinnedId = pinnedByUser[slot]
            val candidates = ConduitRecipeRegistry.candidatesForSlot(slot, vec)
                .filter { it.id !in bannedByUser && it.id !in failedIds }
                .filter { pinnedId == null || it.id == pinnedId }
                .filter { it.requires(vec, activeCaps) }
                .filter { cand ->
                    (0 until depth).all { i ->
                        val prev = chosen[i]
                        prev == null || (cand.id !in prev.conflictsWith && prev.id !in cand.conflictsWith)
                    }
                }

            for (cand in candidates) {
                log("[CTOR:${slot.index} ${slot.shortTag}] Testing ${cand.id} (${cand.title})...")
                callbacks.onSlot(SlotBuildUpdate(slot, "testing", cand.id, cand.title))

                val partial = (0 until depth).mapNotNull { chosen[it] } + cand
                // Apply *_PROBE_ONLY tokens ONLY when testing the recipe that owns them (e.g. GMEM_GLOVEBOX_SPLIT K2),
                // so downstream K4/K5 verify full GMEM outside the Glovebox and auto-backtrack to SYSMEM_CONTAINED if global sysmem is needed!
                val (pSet, pUnset, _) = mergeRecipesToIr(partial, vec, cfg, caps, probeOwnerId = cand.id)
                val verdict = runKernel(cand.probeKernel, cand, pSet, pUnset)

                if (verdict.passed) {
                    chosen[depth] = cand
                    verdictBySlot[slot] = verdict
                    val isGloveboxed = cand.gloveboxGlobalMask != 0 || cand.gloveboxScopedEntries.isNotEmpty()
                    val st = if (isGloveboxed) "quarantined" else "passed"
                    val det = buildString {
                        append(cand.id)
                        if (verdict.latencyMs > 0) append(" • ${verdict.latencyMs}ms")
                        if (verdict.crcHex != "0x00000000") append(" • crc=${verdict.crcHex}")
                        if (verdict.renderer.isNotBlank()) append(" • ${verdict.renderer.take(40)}")
                    }
                    log("  [PASS] $det")
                    callbacks.onSlot(SlotBuildUpdate(slot, st, cand.id, det))

                    // Failures are path-scoped: snapshot the set so everything recorded
                    // inside the subtree we are about to abandon can be rolled back — a
                    // recipe that failed under THIS prefix may pass under a rotated one,
                    // and a global prune would make the solver miss valid solutions.
                    val failedAtEntry = failedIds.toList()

                    if (solve(depth + 1, activeCaps + cand.provides)) {
                        return true
                    }
                    // Backtrack: discard failures measured only under the abandoned prefix.
                    val extras = failedIds.toList().drop(failedAtEntry.size)
                    if (extras.isNotEmpty()) failedIds.removeAll(extras.toSet())
                    log("  [BACKTRACK] ${cand.id} invalidated downstream; rotating ${slot.shortTag}...")
                    callbacks.onSlot(SlotBuildUpdate(slot, "backtrack", cand.id, "Downstream backtrack"))
                    chosen[depth] = null
                    verdictBySlot.remove(slot)
                } else {
                    failedIds += cand.id
                    log("  [FAIL] ${cand.id}: ${verdict.reason}")
                    callbacks.onSlot(SlotBuildUpdate(slot, "failed", cand.id, verdict.reason))
                }
            }
            return false
        }

        val solved = solve(0, emptySet())

        // Optional informational DMA-BUF export + pitch alignment probe when Vulkan HW succeeded
        if (solved && !noCompilerOffline && chosen.any { it?.id == "ICD_TURNIP_KGSL" || it?.id == "ICD_PANVK_MALI" }) {
            val allChosen = chosen.filterNotNull()
            val (pSet, pUnset, _) = mergeRecipesToIr(allChosen, vec, cfg, caps, probeOwnerId = null)
            val shaderRecipe = allChosen.firstOrNull { it.slot == CtorSlot.SHADER_FRONTEND } ?: allChosen.first()
            val dmaVerdict = runKernel(ProbeKernelId.K5_DMABUF_STRIDE, shaderRecipe, pSet, pUnset)
            vec = vec.copy(dmabufExportOk = dmaVerdict.dmabufOk, dmabufPitchAlignBytes = dmaVerdict.pitchAlign)
            log("[PROBE:DMABUF] export=${dmaVerdict.dmabufOk} pitchAlign=${dmaVerdict.pitchAlign}B ${if (!dmaVerdict.dmabufOk) "(${dmaVerdict.reason})" else ""}")
        }

        // Clean shutdown of persistent bench worker
        runCatching {
            writer.write("QUIT\n")
            writer.flush()
            proc.waitFor(800L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        // R9-21: same tree-kill on clean teardown — the exec'd bench server leaves
        // Xvfb :89 reparented to init otherwise.
        runCatching { com.entropic.linux.runtime.HostProcessTree.killTreeForcibly(proc) }

        if (!solved) {
            val msg = "No valid constructor combination passed mandatory pixel verification."
            log("[ERR] $msg")
            return@withContext AdapterBuildOutcome(false, null, msg, logLines)
        }

        val finalRecipes = chosen.filterNotNull()
        val chosenMap = finalRecipes.associate { it.slot to it.id }
        val (compiledSet, compiledUnset, compiledDri) = mergeRecipesToIr(finalRecipes, vec, cfg, caps, probeOwnerId = null)

        // Merge Glovebox policies (recipe-declared + user workbench entries)
        var gbGlobal = 0
        val gbMap = LinkedHashMap<String, GloveboxEntryRecord>()
        finalRecipes.forEach { r ->
            gbGlobal = gbGlobal or r.gloveboxGlobalMask
            r.gloveboxScopedEntries.forEach { e ->
                val cur = gbMap[e.commName]
                gbMap[e.commName] = if (cur == null) e else cur.copy(policyMask = cur.policyMask or e.policyMask)
            }
        }
        // R14 (audit M-19): workbench entries must OR into the recipe-validated records,
        // not REPLACE them — a replacing workbench entry could drop the SYSMEM quarantine
        // a probe kernel validated (the sealed shm would silently un-quarantine a comm).
        extraGloveboxEntries.forEach { e ->
            if (e.commName.isNotBlank()) {
                val cur = gbMap[e.commName]
                gbMap[e.commName] = if (cur == null) e else cur.copy(policyMask = cur.policyMask or e.policyMask)
            }
        }
        val gbEntries = gbMap.values.toList()

        val resolvedPipe = finalRecipes.firstNotNullOfOrNull { it.mapsToGpuPipe } ?: GpuPipe.SOFTWARE
        val resolvedDriver = finalRecipes.firstNotNullOfOrNull { it.mapsToDisplayDriver } ?: DisplayDriver.X11_SW_HWC
        val verifiedRenderer = verdictBySlot[CtorSlot.WSI_PRESENT]?.renderer?.ifBlank { null }
            ?: verdictBySlot[CtorSlot.SHADER_FRONTEND]?.renderer?.ifBlank { null }
            ?: resolvedPipe.displayLabel

        val scorecard = computeScorecard(vec, finalRecipes, verdictBySlot)
        val fp = computeAdapterFingerprint(distro.mesaAbiKey, cfg.displayDriver.wireValue)

        val adapter = ResolvedConduitAdapter(
            schemaVersion = ResolvedConduitAdapter.CURRENT_SCHEMA_VERSION,
            distroId = distro.id,
            fingerprint = fp,
            builtAtMs = System.currentTimeMillis(),
            buildMode = buildMode,
            silicon = vec,
            chosenRecipeIds = chosenMap,
            compiledEnvSet = compiledSet,
            compiledEnvUnset = compiledUnset,
            compiledDriconf = compiledDri,
            gloveboxGlobalMask = gbGlobal,
            gloveboxEntries = gbEntries,
            resolvedGpuPipe = resolvedPipe,
            resolvedDisplayDriver = resolvedDriver,
            verifiedRenderer = verifiedRenderer,
            scorecard = scorecard
        )

        val sealed = ConduitAdapterStore.saveAsPrimary(context, adapter)
        if (sealed) {
            compileAdapterIntoRuntime(adapter, rtDir)
            val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
            if (ConduitAdapterStore.saveAsBlueprint(context, adapter, hwSig)) {
                log("[BLUEPRINT] Saved as device Master Silicon Blueprint (${scorecard.percentage}% • ${distro.id}).")
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - tStart
        val summary = "Primary Adapter Sealed (${scorecard.actualTotal}/${scorecard.potentialTotal} = ${scorecard.percentage}%) • $verifiedRenderer • ${elapsed}ms"
        log("[SEALED] $summary")
        if (gbEntries.isNotEmpty() || gbGlobal != 0) {
            log("[GLOVEBOX] global=${GloveboxBits.describeMask(gbGlobal)} | scoped=${gbEntries.joinToString { "${it.commName}[${GloveboxBits.describeMask(it.policyMask)}]" }}")
        }

        AdapterBuildOutcome(sealed, adapter, summary, logLines)
    }

    /**
     * Clones the device's verified Master Silicon Blueprint and adapts ONLY distro-specific
     * parameters (libc boundary, mesaAbiKey vault paths, DisplayDriver WSI slot, VRAM budget)
     * before saving & assigning it as that distro's Primary Adapter (< 3 ms, zero container boot).
     */
    fun cloneFromBlueprint(
        blueprint: ResolvedConduitAdapter,
        targetDistro: DistroDefinition,
        targetCfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        prefs: PrefsStore? = null,
        overwriteAdvanced: Boolean = false
    ): ResolvedConduitAdapter? {
        if (!overwriteAdvanced) {
            val existing = ConduitAdapterStore.loadPrimary(context, targetDistro.id)
            if (existing != null && existing.buildMode == "advanced" && existing.scorecard.pixelGatePassed) {
                return existing
            }
        }

        val rootfs = EntropicContracts.distroBaseDir(context, targetDistro.id)
        val tier1 = buildTierP1Vector(targetDistro, targetCfg, caps, rootfs)
        val isMusl = targetDistro.libc.equals("musl", ignoreCase = true)

        // Preserve every empirically measured physical silicon field from the Master Blueprint,
        // substituting ONLY targetDistro's vault paths, ABI key, and requested DisplayDriver.
        val adaptedVec = blueprint.silicon.copy(
            abiKey = targetDistro.mesaAbiKey,
            requestedDriverWire = tier1.requestedDriverWire,
            hasKgslVault = if (isMusl) false else tier1.hasKgslVault,
            hasPanvkVault = if (isMusl) false else tier1.hasPanvkVault,
            hasTermuxVa = tier1.hasTermuxVa,
            hasXvfb = tier1.hasXvfb,
            hasEglProxy = tier1.hasEglProxy,
            kgslVaultLibPath = if (isMusl) "" else tier1.kgslVaultLibPath,
            kgslVaultDriPath = if (isMusl) "" else tier1.kgslVaultDriPath,
            kgslVaultIcdPath = if (isMusl) "" else tier1.kgslVaultIcdPath,
            panvkVaultLibPath = if (isMusl) "" else tier1.panvkVaultLibPath,
            panvkVaultDriPath = if (isMusl) "" else tier1.panvkVaultDriPath,
            panvkVaultIcdPath = if (isMusl) "" else tier1.panvkVaultIcdPath
        )

        val needSoftwareFloor = isMusl ||
            targetCfg.displayDriver == DisplayDriver.X11_SW_HWC ||
            targetCfg.displayDriver == DisplayDriver.WEBVIEW_FLOOR ||
            (blueprint.resolvedGpuPipe == GpuPipe.TURNIP_ZINK && !adaptedVec.hasKgslVault) ||
            (blueprint.resolvedGpuPipe == GpuPipe.FREEDRENO && !adaptedVec.hasKgslVault) ||
            (blueprint.resolvedGpuPipe == GpuPipe.PANVK_ZINK && !adaptedVec.hasPanvkVault)

        val resolvedRecipes = mutableListOf<CtorRecipe>()
        // Accumulated capability tokens from the recipes chosen so far — used to validate
        // each clone pick's requires() contract exactly like the live solver does, so the
        // clone can never carry an unsatisfiable cross-slot combination.
        var accumulatedCaps = emptySet<CapToken>()
        for (slot in CtorSlot.ordered) {
            val picked = when {
                needSoftwareFloor && slot == CtorSlot.SHADER_FRONTEND ->
                    ConduitRecipeRegistry.findById("ICD_LLVMPIPE_CPU", adaptedVec)
                needSoftwareFloor && slot == CtorSlot.TILE_BINNING ->
                    ConduitRecipeRegistry.findById("BINNING_BYPASS_SW", adaptedVec)
                needSoftwareFloor && slot == CtorSlot.COMPRESSION_TILING ->
                    ConduitRecipeRegistry.findById("COMPRESSION_LINEAR_SW", adaptedVec)
                needSoftwareFloor && slot == CtorSlot.GL_TRANSLATOR ->
                    ConduitRecipeRegistry.findById("GL_SWRAST_FLOOR", adaptedVec)
                slot == CtorSlot.WSI_PRESENT -> {
                    val wantId = when (targetCfg.displayDriver) {
                        DisplayDriver.WAYLAND_DMABUF ->
                            if (needSoftwareFloor) "WSI_WAYLAND_SHM_SW" else "WSI_WAYLAND_DMABUF_HWC"
                        DisplayDriver.WAYLAND_SHM ->
                            if (needSoftwareFloor) "WSI_WAYLAND_SHM_SW" else "WSI_WAYLAND_SHM_HWC"
                        DisplayDriver.X11_SW_HWC -> "WSI_X11_SAFE_2D"
                        DisplayDriver.WEBVIEW_FLOOR -> "WSI_WEBVIEW_TOKEN_PTY"
                        DisplayDriver.X11_ZINK_HWC, DisplayDriver.AUTO -> {
                            if (needSoftwareFloor) {
                                "WSI_X11_SAFE_2D"
                            } else {
                                // Inherit the blueprint's WSI ONLY when it is an X11-lane
                                // recipe. A blueprint solved on a Wayland lane must never be
                                // cloned onto an X11/AUTO target: the guest never set up a
                                // Wayland compositor socket, yet the sealed adapter would
                                // carry WAYLAND_DISPLAY/XDG_SESSION_TYPE=wayland env and a
                                // Wayland resolvedDisplayDriver — then get latched into prefs.
                                val bpWsi = blueprint.chosenRecipeIds[slot]
                                    ?.let { ConduitRecipeRegistry.findById(it, adaptedVec) }
                                if (bpWsi != null && bpWsi.mapsToDisplayDriver == DisplayDriver.X11_ZINK_HWC) {
                                    bpWsi.id
                                } else {
                                    "WSI_X11_EGL_PROXY_PBO"
                                }
                            }
                        }
                    }
                    ConduitRecipeRegistry.findById(wantId, adaptedVec)
                        ?: ConduitRecipeRegistry.candidatesForSlot(slot, adaptedVec)
                            .filter { it.mapsToDisplayDriver == DisplayDriver.X11_ZINK_HWC || it.mapsToDisplayDriver == DisplayDriver.X11_SW_HWC }
                            .firstOrNull { it.requires(adaptedVec, accumulatedCaps) }
                }
                else -> {
                    val bpId = blueprint.chosenRecipeIds[slot]
                    // E1: a SOFTWARE blueprint (any musl build — vaults are disabled there, so
                    // they always solve to llvmpipe) must never have its software recipes
                    // cloned verbatim onto a hardware-capable glibc target: the old inherit
                    // path re-sealed ICD_LLVMPIPE_CPU / GL_SWRAST_FLOOR / BINNING_BYPASS_SW
                    // together with the blueprint's "verified" scorecard, booting Debian in
                    // llvmpipe while Settings greyed out the Adreno pipe citing a musl error.
                    // Re-solve hardware slots from the TARGET's own silicon vector instead.
                    val inheritOk = blueprint.resolvedGpuPipe != GpuPipe.SOFTWARE ||
                        isMusl || needSoftwareFloor
                    (if (inheritOk) bpId?.let { ConduitRecipeRegistry.findById(it, adaptedVec) } else null)
                        ?: ConduitRecipeRegistry.candidatesForSlot(slot, adaptedVec).firstOrNull()
                }
            }
            // Cross-slot contract enforcement for every pick (inherited or fallback): if
            // the recipe's requires() is not satisfied by the silicon vector plus the
            // tokens the earlier slots actually provide, substitute the first candidate
            // that IS satisfiable instead of sealing a broken combination.
            // R14 (audit M-21/CC-4): solve() also enforces conflictsWith bidirectionally;
            // the clone validated only the requires() contract, so a future recipe pair
            // that conflicts on non-token grounds could seal an unsatisfiable combination
            // through the clone path (every CURRENT pair is mirrored by token requires,
            // so this is latent hardening — and the comment above no longer overclaims).
            fun conflictsAny(candidate: CtorRecipe): Boolean =
                resolvedRecipes.any { r -> r.conflictsWith.contains(candidate.id) || candidate.conflictsWith.contains(r.id) }
            val validated = if (picked != null && (!picked.requires(adaptedVec, accumulatedCaps) || conflictsAny(picked))) {
                ConduitRecipeRegistry.candidatesForSlot(slot, adaptedVec)
                    .firstOrNull { it.requires(adaptedVec, accumulatedCaps) && !conflictsAny(it) }
            } else {
                picked
            }
            if (validated != null) {
                resolvedRecipes += validated
                accumulatedCaps += validated.provides
            }
        }

        val (compiledSet, compiledUnset, compiledDri) = mergeRecipesToIr(
            resolvedRecipes, adaptedVec, targetCfg, caps, probeOwnerId = null
        )
        val chosenMap = resolvedRecipes.associate { it.slot to it.id }
        val resolvedPipe = resolvedRecipes.firstNotNullOfOrNull { it.mapsToGpuPipe } ?: GpuPipe.SOFTWARE
        val resolvedDriver = resolvedRecipes.firstNotNullOfOrNull { it.mapsToDisplayDriver } ?: DisplayDriver.X11_SW_HWC
        val reSolvedFromSoftware = blueprint.resolvedGpuPipe == GpuPipe.SOFTWARE && resolvedPipe != GpuPipe.SOFTWARE
        val verifiedRenderer = if (resolvedPipe == GpuPipe.SOFTWARE) {
            "llvmpipe (${if (isMusl) "musl" else "Safe 2D"})"
        } else if (reSolvedFromSoftware) {
            // E1: a re-solved hardware clone must not inherit the software blueprint's
            // renderer string ("llvmpipe (musl)") as its verified renderer.
            resolvedPipe.displayLabel
        } else {
            blueprint.verifiedRenderer
        }

        val scorecard = if (resolvedPipe == blueprint.resolvedGpuPipe && resolvedDriver == blueprint.resolvedDisplayDriver) {
            blueprint.scorecard
        } else {
            computeScorecard(adaptedVec, resolvedRecipes, emptyMap())
        }

        val fp = computeAdapterFingerprint(targetDistro.mesaAbiKey, targetCfg.displayDriver.wireValue)
        val clone = ResolvedConduitAdapter(
            schemaVersion = ResolvedConduitAdapter.CURRENT_SCHEMA_VERSION,
            distroId = targetDistro.id,
            fingerprint = fp,
            builtAtMs = System.currentTimeMillis(),
            buildMode = "cloned_from:${blueprint.distroId}",
            silicon = adaptedVec,
            chosenRecipeIds = chosenMap,
            compiledEnvSet = compiledSet,
            compiledEnvUnset = compiledUnset,
            compiledDriconf = compiledDri,
            /* R9-22: derive the Glovebox policy from the recipes THIS clone actually
             * resolved (the primary build's exact merge), not from the blueprint's —
             * a WSI/ICD lane switch or a validated substitution can pick recipes with
             * a different quarantined mask, and the sealed cube_glovebox.shm must agree
             * with the chosen recipes (README §3: quarantines are scoped, never global
             * downgrades). */
            gloveboxGlobalMask = if (needSoftwareFloor) 0 else resolvedRecipes.fold(0) { acc, r -> acc or r.gloveboxGlobalMask },
            gloveboxEntries = if (needSoftwareFloor) emptyList() else run {
                val gbMap = LinkedHashMap<String, GloveboxEntryRecord>()
                resolvedRecipes.forEach { r ->
                    r.gloveboxScopedEntries.forEach { e ->
                        val cur = gbMap[e.commName]
                        gbMap[e.commName] = if (cur == null) e else cur.copy(policyMask = cur.policyMask or e.policyMask)
                    }
                }
                gbMap.values.toList()
            },
            resolvedGpuPipe = resolvedPipe,
            resolvedDisplayDriver = resolvedDriver,
            verifiedRenderer = verifiedRenderer,
            scorecard = scorecard
        )

        val saved = ConduitAdapterStore.saveAsPrimary(context, clone)
        if (!saved) return null
        compileAdapterIntoRuntime(clone, EntropicContracts.nodeRuntimeDir(context, targetDistro.id))

        // Project device Elimination Chamber onto cloned distro so Settings immediately greys out unsupported modes
        runCatching {
            val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
            val bpChamber = EliminationChamberStore.loadBlueprint(context, hwSig)
            if (bpChamber != null) {
                EliminationChamberStore.projectFromBlueprint(context, bpChamber, targetDistro, caps, supervisor.vaultManager)
            }
        }

        if (prefs != null) {
            val probeFp = supervisor.hardwareProbe.computeFingerprint(targetDistro.mesaAbiKey, supervisor.vaultManager)
            prefs.latchResolvedPipe(targetDistro.id, clone.resolvedGpuPipe, clone.verifiedRenderer, probeFp, targetDistro.defaultDe)
            prefs.updateDistroConfig(targetDistro.id, targetDistro.defaultDe) { cur ->
                cur.copy(
                    latchedDisplayDriver = if (cur.displayDriver == DisplayDriver.AUTO) clone.resolvedDisplayDriver else cur.displayDriver,
                    displayDriverSummary = "Blueprint Clone ${clone.scorecard.percentage}% (${clone.verifiedRenderer.take(28)})"
                )
            }
        }
        return clone
    }

    /** Clones the Master Blueprint to every other installed distro on this device. */
    fun cloneBlueprintToInstalledDistros(
        blueprint: ResolvedConduitAdapter,
        catalog: DistroCatalog,
        prefs: PrefsStore,
        caps: DeviceCaps,
        overwriteAdvanced: Boolean = false,
        onLog: (String) -> Unit = {}
    ): Int {
        var cloned = 0
        for (def in catalog.allDistros()) {
            if (def.id == blueprint.distroId && !ConduitAdapterStore.needsBuild(context, def.id)) continue
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            if (!cfg.isDeployed || !EntropicContracts.isDistroFilesystemReady(context, def.id)) continue
            val res = cloneFromBlueprint(blueprint, def, cfg, caps, prefs, overwriteAdvanced)
            if (res != null && res.buildMode.startsWith("cloned_from:")) {
                cloned++
                onLog("[BLUEPRINT] Cloned (${res.scorecard.percentage}% • ${res.resolvedGpuPipe.wireValue}) -> ${def.displayName}")
            }
        }
        return cloned
    }

    /** Writes compiled driconf and cube_glovebox.shm into a hydrant's runtime directory. */
    fun compileAdapterIntoRuntime(adapter: ResolvedConduitAdapter, runtimeDir: File) {
        runtimeDir.mkdirs()
        // 1. Write 4 KB Bi-Directional Glovebox SHM
        GloveboxIo.writeShm(
            file = File(runtimeDir, EntropicContracts.FILE_GLOVEBOX_SHM),
            globalMask = adapter.gloveboxGlobalMask,
            entries = adapter.gloveboxEntries
        )
        // 2. Write single-source driconf/00-entropic.conf (or remove stale file when empty)
        val drircFile = File(runtimeDir, "driconf/00-entropic.conf")
        if (adapter.compiledDriconf.isNotEmpty()) {
            runCatching {
                drircFile.parentFile?.mkdirs()
                val escXml: (String) -> String = { s ->
                    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                }
                val opts = adapter.compiledDriconf.entries.joinToString("\n") { (k, v) ->
                    "      <option name=\"${escXml(k)}\" value=\"${escXml(v)}\" />"
                }
                drircFile.writeText(
                    "<driconf>\n  <device>\n    <application name=\"Default\">\n$opts\n    </application>\n  </device>\n</driconf>\n"
                )
            }
        } else {
            runCatching { drircFile.delete() }
        }
    }

    fun computeAdapterFingerprint(abiKey: String, requestedDriverWire: String): String {
        val base = supervisor.hardwareProbe.computeFingerprint(abiKey, supervisor.vaultManager)
        return "$base|$requestedDriverWire|s${ResolvedConduitAdapter.CURRENT_SCHEMA_VERSION}"
    }

    private fun buildTierP1Vector(
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        rootfs: File
    ): SiliconVector {
        val vm = supervisor.vaultManager
        val kgslReady = vm.isVaultReady(distro.mesaAbiKey, "kgsl")
        val (kgslLib, kgslDri) = if (kgslReady) vm.buildGuestLibPaths(distro.mesaAbiKey, "kgsl") else ("" to "")
        val kgslIcd = if (kgslReady) vm.findIcdJsonPath(distro.mesaAbiKey, "kgsl", listOf("freedreno", "turnip")).orEmpty() else ""

        val panvkReady = vm.isVaultReady(distro.mesaAbiKey, "panvk")
        val (panvkLib, panvkDri) = if (panvkReady) vm.buildGuestLibPaths(distro.mesaAbiKey, "panvk") else ("" to "")
        val panvkIcd = if (panvkReady) vm.findIcdJsonPath(distro.mesaAbiKey, "panvk", listOf("panfrost", "panvk")).orEmpty() else ""

        val reqDrv = cfg.displayDriver.wireValue

        return SiliconVector.collectHostTierP1(
            context = context,
            caps = caps,
            abiKey = distro.mesaAbiKey,
            requestedDriverWire = reqDrv,
            rootfsDir = rootfs,
            kgslVaultReady = kgslReady,
            kgslLibPath = kgslLib,
            kgslDriPath = kgslDri,
            kgslIcdPath = kgslIcd,
            panvkVaultReady = panvkReady,
            panvkLibPath = panvkLib,
            panvkDriPath = panvkDri,
            panvkIcdPath = panvkIcd
        )
    }

    private fun mergeRecipesToIr(
        recipes: List<CtorRecipe>,
        vec: SiliconVector,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        probeOwnerId: String?
    ): Triple<Map<String, String>, Set<String>, Map<String, String>> {
        val resolvedPipe = recipes.firstNotNullOfOrNull { it.mapsToGpuPipe } ?: GpuPipe.SOFTWARE
        val resolvedDriver = recipes.firstNotNullOfOrNull { it.mapsToDisplayDriver } ?: DisplayDriver.X11_SW_HWC
        val vramPlan = VramBudgetPolicy.resolvePlan(caps, null, cfg, resolvedPipe, resolvedDriver)
        val shaderCacheMb = (vramPlan.resolvedVramMb / 4).coerceIn(64, 1024)
        val shmMaxMb = (vramPlan.resolvedVramMb / 2).coerceIn(64, 1024)
        val minImg = if (vramPlan.resolvedVramMb >= 1024) "4" else "3"
        val lpThreads = caps.perfCoreCount.coerceIn(1, 6).toString()

        val vars = mapOf(
            "KGSL_LIB_PATH" to vec.kgslVaultLibPath,
            "KGSL_DRI_PATH" to vec.kgslVaultDriPath,
            "KGSL_ICD_PATH" to vec.kgslVaultIcdPath,
            "PANVK_LIB_PATH" to vec.panvkVaultLibPath,
            "PANVK_DRI_PATH" to vec.panvkVaultDriPath,
            "PANVK_ICD_PATH" to vec.panvkVaultIcdPath,
            "VRAM_MB" to vramPlan.resolvedVramMb.toString(),
            "SHM_MAX_MB" to shmMaxMb.toString(),
            "SHADER_CACHE_MB" to shaderCacheMb.toString(),
            "PERF_CORES" to vec.perfCoreMask,
            "MIN_IMG" to minImg,
            "LP_THREADS" to lpThreads,
            "TARGET_HZ" to vec.hzMax.coerceIn(30, 240).toString()
        )
        fun expand(s: String): String {
            var out = s
            vars.forEach { (k, v) -> out = out.replace("{{$k}}", v) }
            return out
        }

        val envSet = LinkedHashMap<String, String>()
        val csvAcc = LinkedHashMap<String, LinkedHashSet<String>>()
        val envUnset = LinkedHashSet<String>()
        val driconf = LinkedHashMap<String, String>()

        for (r in recipes) {
            r.envUnset.forEach { k ->
                envSet.remove(k)
                csvAcc.remove(k)
                envUnset += k
            }
            r.envSet.forEach { (k, raw) ->
                val v = expand(raw)
                if (v.isNotBlank()) {
                    envUnset.remove(k)
                    envSet[k] = v
                }
            }
            r.envCsvAppend.forEach { (rawK, rawV) ->
                val isProbeOnly = rawK.endsWith("_PROBE_ONLY")
                if (isProbeOnly && probeOwnerId != r.id) return@forEach
                val k = rawK.removeSuffix("_PROBE_ONLY")
                val v = expand(rawV)
                if (v.isNotBlank()) {
                    envUnset.remove(k)
                    val set = csvAcc.getOrPut(k) { LinkedHashSet() }
                    v.split(',').map { it.trim() }.filter { it.isNotBlank() }.forEach { set += it }
                }
            }
            r.driconfOpts.forEach { (k, raw) ->
                driconf[k] = expand(raw)
            }
        }
        csvAcc.forEach { (k, tokens) ->
            if (tokens.isNotEmpty()) envSet[k] = tokens.joinToString(",")
        }
        return Triple(envSet, envUnset, driconf)
    }

    private fun computeScorecard(
        vec: SiliconVector,
        recipes: List<CtorRecipe>,
        verdicts: Map<CtorSlot, KernelVerdict>
    ): CapabilityScorecard {
        var pot = 0
        var act = 0
        val entries = mutableListOf<SubsystemScoreEntry>()
        for (r in recipes) {
            val slotPot = when (r.slot) {
                CtorSlot.KMD_BUS -> if (vec.hasHardwareGpuNode) 10 else 5
                CtorSlot.UMA_MEMORY -> 5
                CtorSlot.SHADER_FRONTEND -> if (vec.hasHardwareGpuNode) 20 else 5
                CtorSlot.TILE_BINNING -> if (vec.hasHardwareGpuNode) 10 else 2
                CtorSlot.COMPRESSION_TILING -> if (vec.hasHardwareGpuNode) 10 else 2
                CtorSlot.GL_TRANSLATOR -> if (vec.hasHardwareGpuNode) 15 else 5
                CtorSlot.WSI_PRESENT -> 15
                CtorSlot.MEDIA_DSP -> if (vec.hasHwVideoCodecs) 10 else 3
                CtorSlot.AUDIO_STREAM -> 5
            }
            val rawAct = (r.weightPoints * r.realizationRatio).toInt().coerceIn(0, slotPot)
            pot += slotPot
            act += rawAct
            val v = verdicts[r.slot]
            val status = when {
                r.gloveboxScopedEntries.isNotEmpty() || r.gloveboxGlobalMask != 0 -> "GLOVEBOX"
                v != null && v.passed -> "VERIFIED"
                else -> "ACTIVE"
            }
            val det = buildString {
                if (v != null && v.latencyMs > 0) append("${v.latencyMs}ms ")
                if (r.gloveboxScopedEntries.isNotEmpty()) {
                    append("Scoped: ${r.gloveboxScopedEntries.joinToString { it.commName }}")
                } else if (r.gloveboxGlobalMask != 0) {
                    append("Mask: ${GloveboxBits.describeMask(r.gloveboxGlobalMask)}")
                } else {
                    append(r.description.take(56))
                }
            }.trim()
            entries += SubsystemScoreEntry(r.slot, r.id, r.title, slotPot, rawAct, status, det)
        }
        val pct = if (pot > 0) ((act * 100.0) / pot).toInt().coerceIn(0, 100) else 0
        val pixelOk = verdicts[CtorSlot.WSI_PRESENT]?.passed ?: true
        return CapabilityScorecard(pot, act, pct, pixelOk, entries)
    }

    private fun stageBenchAndProxySources(rtDir: File) {
        listOf("entropic-cube-bench.c", "entropic-egl-present.c").forEach { assetName ->
            runCatching {
                val out = File(rtDir, assetName)
                context.assets.open("scripts/$assetName").use { inp ->
                    out.outputStream().use { fos -> inp.copyTo(fos) }
                }
            }
        }
    }

    private fun buildCompileBenchShellSnippet(): String =
        "CC=''; command -v gcc >/dev/null 2>&1 && CC=gcc; [ -z \"\$CC\" ] && command -v clang >/dev/null 2>&1 && CC=clang; " +
            "[ -z \"\$CC\" ] && command -v cc >/dev/null 2>&1 && CC=cc; " +
            "SRC=/tmp/entropic/entropic-cube-bench.c; BIN=/usr/local/bin/entropic-cube-bench; VER=/usr/local/share/entropic-cube-bench.ver; " +
            "if [ -f \"\$SRC\" ] && [ -n \"\$CC\" ]; then " +
            "H=\$(cksum \"\$SRC\" | awk '{print \$1\"-\"\$2}'); " +
            "if [ ! -x \"\$BIN\" ] || [ \"\$(cat \"\$VER\" 2>/dev/null || true)\" != \"\$H\" ]; then " +
            "mkdir -p /usr/local/bin /usr/local/share; " +
            "env -u LD_LIBRARY_PATH -u LD_PRELOAD \"\$CC\" -O2 -Wall -Wextra \"\$SRC\" -o \"\$BIN.tmp.\$\$\" -ldl -lm 2>&1 " +
            "&& mv -f \"\$BIN.tmp.\$\$\" \"\$BIN\" && chmod 0755 \"\$BIN\" && printf '%s\\n' \"\$H\" > \"\$VER\" " +
            "|| rm -f \"\$BIN.tmp.\$\$\" 2>/dev/null; " +
            "fi; fi"

    private fun buildCompileEglProxyShellSnippet(): String =
        "CC=''; command -v gcc >/dev/null 2>&1 && CC=gcc; [ -z \"\$CC\" ] && command -v clang >/dev/null 2>&1 && CC=clang; " +
            "ESRC=/tmp/entropic/entropic-egl-present.c; ESO=/usr/local/lib/libEGL_entropic.so; EVER=/usr/local/share/entropic-egl-present.ver; " +
            "if [ -f \"\$ESRC\" ] && [ -n \"\$CC\" ]; then " +
            "EH=\$(cksum \"\$ESRC\" | awk '{print \$1\"-\"\$2}'); " +
            "if [ ! -f \"\$ESO\" ] || [ \"\$(cat \"\$EVER\" 2>/dev/null || true)\" != \"\$EH\" ]; then " +
            "mkdir -p /usr/local/lib /usr/local/share; " +
            "env -u LD_LIBRARY_PATH -u LD_PRELOAD \"\$CC\" -O2 -shared -fPIC \"\$ESRC\" -o \"\$ESO.tmp.\$\$\" -ldl -lpthread 2>/dev/null " +
            "&& mv -f \"\$ESO.tmp.\$\$\" \"\$ESO\" && chmod 0755 \"\$ESO\" && printf '%s\\n' \"\$EH\" > \"\$EVER\" " +
            "|| rm -f \"\$ESO.tmp.\$\$\" 2>/dev/null; " +
            "fi; fi"

    private fun decodePreviewBitmap(file: File): Bitmap? = runCatching {
        val bytes = file.readBytes()
        if (bytes.size < 320 * 180 * 4) return@runCatching null
        val bmp = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes, 0, 320 * 180 * 4))
        bmp
    }.getOrNull()
}
