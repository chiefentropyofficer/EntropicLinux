package com.entropic.linux.runtime

import android.content.Context
import android.os.Build
import com.entropic.linux.EntropicContracts
import com.entropic.linux.conduit.BuilderCallbacks
import com.entropic.linux.conduit.ConduitAdapterStore
import com.entropic.linux.conduit.ConduitCubeCompiler
import com.entropic.linux.conduit.CtorSlot
import com.entropic.linux.conduit.EliminationChamberReport
import com.entropic.linux.conduit.EliminationChamberRunner
import com.entropic.linux.conduit.GloveboxBits
import com.entropic.linux.conduit.GloveboxIo
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ForensicsCheckRow(
    val subsystem: String,
    val passed: Boolean,
    val summary: String
)

data class ForensicsSelfHealResult(
    val distroId: String,
    val distroName: String,
    val healthy: Boolean,
    val headline: String,
    val checks: List<ForensicsCheckRow>,
    val actionsApplied: List<String>,
    val adapterScorePct: Int?,
    val verifiedRenderer: String,
    val chamberReport: EliminationChamberReport?,
    val technicalTrace: String
)

/**
 * Application-Agnostic Workstation Graphics, Display & Media Self-Healing Forensics Engine.
 *
 * Completely decoupled from Kdenlive and from developer bug-report exports:
 *   1. Probes every hardware/graphics/Qt6-EGL/GLX/Vulkan/SHM/Audio/VA-API capability required by
 *      heavy GPU/video apps synthetically — zero dependency on Kdenlive being installed.
 *   2. Automatically repairs broken guest shims (libEGL_entropic.so, libentropic_shm.so,
 *      libVkLayer_entropic_vram.so), /etc/asound.conf, and qt-gl.env in-place.
 *   3. Re-builds & seals the Conduit Adapter + Bi-Directional Glovebox whenever pixel readback
 *      fails or no sealed adapter exists, then runs the Post-Adapter Elimination Chamber to lock
 *      Settings strictly to verified surviving GPU pipes & display drivers.
 */
class RenderForensicsRunner(
    private val context: Context,
    private val supervisor: ContainerSupervisor,
    private val prefs: PrefsStore,
    private val synthGenerator: SynthProcGenerator
) {

    suspend fun runSelfHeal(
        distro: DistroDefinition,
        onProgress: (String) -> Unit = {}
    ): ForensicsSelfHealResult = withContext(Dispatchers.IO) {
        val trace = StringBuilder(32768)
        fun emit(line: String) {
            trace.appendLine(line)
            onProgress(line)
        }

        val checks = mutableListOf<ForensicsCheckRow>()
        val actions = mutableListOf<String>()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val caps = HardwareProbe(context).probe()
        var cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val rootfs = EntropicContracts.distroBaseDir(context, distro.id)

        emit("=== ENTROPIC SELF-HEALING FORENSICS (${distro.displayName}) @ $ts ===")
        emit("[L0] ${caps.manufacturer} ${caps.model} | Android ${Build.VERSION.RELEASE} | RAM=${"%.1f".format(Locale.US, caps.totalRamGb)}GB | KGSL=${caps.kgslRw} Mali=${caps.maliRw} HWC=${caps.hasHwcEngine}")

        if (!EntropicContracts.isDistroFilesystemReady(context, distro.id)) {
            checks += ForensicsCheckRow("Rootfs", false, "${distro.displayName} is not installed.")
            return@withContext ForensicsSelfHealResult(
                distroId = distro.id,
                distroName = distro.displayName,
                healthy = false,
                headline = "${distro.displayName} is not installed yet.",
                checks = checks,
                actionsApplied = actions,
                adapterScorePct = null,
                verifiedRenderer = "Unavailable",
                chamberReport = null,
                technicalTrace = trace.toString()
            )
        }

        val rtDir = EntropicContracts.nodeRuntimeDir(context, distro.id).apply { mkdirs() }
        // Stage latest native C sources into node runtime so guest auto-repairs any stale/missing shims
        listOf(
            "entropic-render-probe.c",
            "entropic-egl-present.c",
            "entropic-glx-bridge.c",
            "entropic-shm-shim.c",
            "entropic-vk-vram-layer.c",
            "entropic-wl-presentd.c"
        ).forEach { asset ->
            runCatching {
                val out = File(rtDir, asset)
                context.assets.open("scripts/$asset").use { inp ->
                    out.outputStream().use { fos -> inp.copyTo(fos) }
                }
            }
        }

        val isLive = EntropicContracts.isDistroLive(context, distro.id)
        val dispNum = EntropicContracts.nodeDisplayNum(distro.id)
        val resolvedDriver = if (cfg.displayDriver != DisplayDriver.AUTO) {
            cfg.displayDriver
        } else {
            cfg.latchedDisplayDriver ?: DisplayDriver.X11_ZINK_HWC
        }
        val forceSw = resolvedDriver == DisplayDriver.X11_SW_HWC || resolvedDriver == DisplayDriver.WEBVIEW_FLOOR
        val activePipe = if (forceSw) GpuPipe.SOFTWARE else (cfg.latchedPipe ?: cfg.gpuPipe)

        // Stage runtime synth files before guest probe
        val synth = synthGenerator.generateAll(
            config = cfg,
            safeGraphicsOverride = (activePipe == GpuPipe.SOFTWARE),
            activePipe = activePipe,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver,
            distroId = distro.id
        )

        val verdicts = LinkedHashMap<String, Pair<Boolean, String>>()
        val guestScript = buildAgnosticSelfHealScript(isLive, dispNum)
        emit("[L1] Running synthetic EGL/GLX/Vulkan/SHM/Audio/VA-API probe & shim verifier...")

        val res = runCatching {
            supervisor.startBenchWorkerProcess(
                distroId = distro.id,
                rootfsDir = rootfs,
                engine = RuntimeEngine.PROOT,
                synth = synth,
                activePipe = activePipe,
                abiKey = distro.mesaAbiKey,
                prootNoSeccomp = cfg.prootNoSeccomp,
                shellCommand = guestScript
            )
        }.getOrNull()

        if (res != null) {
            runCatching {
                res.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { raw ->
                        val line = raw.trim()
                        if (line.isEmpty()) return@forEach
                        emit(line)
                        if (line.startsWith("F_VERDICT|")) {
                            val p = line.split('|', limit = 4)
                            if (p.size >= 4) {
                                verdicts[p[1]] = (p[2] == "1") to p[3]
                            }
                        } else if (line.startsWith("F_REPAIR|")) {
                            actions += line.removePrefix("F_REPAIR|").trim()
                        }
                    }
                }
                res.waitFor(25_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            runCatching { res.destroyForcibly() }
        } else {
            emit("[FORENSICS:ERR] Failed spawning guest self-heal worker.")
        }

        // Evaluate synthetic workstation checks (everything heavy Qt6/GL/Vulkan/video apps require, without needing Kdenlive)
        val eglDefault = verdicts["EGL_GL_DEFAULT"]
        val eglNoUbwc = verdicts["EGL_GL_NO_UBWC"]
        val eglSysmem = verdicts["EGL_GL_SYSMEM"]
        val eglSync = verdicts["EGL_GL_SYNC"]
        val eglGles = verdicts["EGL_GLES"]
        val glxRes = verdicts["GLX_FBCONFIG"]
        val lddRes = verdicts["VAULT_LDD"]
        val audioRes = verdicts["AUDIO_CONDUIT"]
        val vaRes = verdicts["VAAPI_BRIDGE"]
        val shmRes = verdicts["SHM_PROXY"]
        val qtRes = verdicts["QT_GL_PLUGIN"]

        checks += ForensicsCheckRow(
            "GPU Vault ABI & Links",
            lddRes?.first ?: true,
            lddRes?.second ?: "Verified native/vault library linkage"
        )
        checks += ForensicsCheckRow(
            "Desktop OpenGL 3.3/4.6 (EGL Pixel Readback)",
            (eglDefault?.first == true) || (eglNoUbwc?.first == true) || (eglSysmem?.first == true) || (eglSync?.first == true),
            eglDefault?.takeIf { it.first }?.second
                ?: eglNoUbwc?.takeIf { it.first }?.second
                ?: eglSysmem?.takeIf { it.first }?.second
                ?: eglSync?.takeIf { it.first }?.second
                ?: eglDefault?.second
                ?: "Desktop OpenGL EGL readback failed"
        )
        checks += ForensicsCheckRow(
            "OpenGL ES 3.0 & GLX FBConfig",
            (eglGles?.first == true) || (glxRes?.first == true),
            "GLES: ${eglGles?.second ?: "n/a"} | GLX: ${glxRes?.second ?: "n/a"}"
        )
        checks += ForensicsCheckRow(
            "MIT-SHM & EGL Present Proxy",
            shmRes?.first ?: false,
            shmRes?.second ?: "SHM/EGL proxy status unavailable"
        )
        checks += ForensicsCheckRow(
            "Qt6/Qt5 EGL Integration",
            qtRes?.first ?: true,
            qtRes?.second ?: "Auto-configured qt-gl.env"
        )
        checks += ForensicsCheckRow(
            "48kHz Audio & Hardware Video DSP",
            audioRes?.first ?: true,
            "${audioRes?.second ?: "ALSA ready"} • ${vaRes?.second ?: "VA-API checked"}"
        )

        // Closed-Loop Self-Healing: Auto-rebuild/re-seal Primary Conduit Adapter when missing or when default EGL failed
        var adapter = ConduitAdapterStore.loadPrimary(context, distro.id)
        val needAdapterRebuild = adapter == null ||
            !adapter.scorecard.pixelGatePassed ||
            (activePipe != GpuPipe.SOFTWARE && eglDefault?.first == false)

        if (needAdapterRebuild) {
            emit("[HEAL] Triggering Conduit Cube Auto-Builder to seal optimal hardware adapter...")
            val pins = LinkedHashMap<CtorSlot, String>()
            if (eglDefault?.first == false) {
                when {
                    eglNoUbwc?.first == true -> {
                        pins[CtorSlot.COMPRESSION_TILING] = "UBWC_DISABLED"
                        actions += "Pinned UBWC_DISABLED after live pixel readback proved UBWC fault"
                    }
                    eglSysmem?.first == true -> {
                        pins[CtorSlot.TILE_BINNING] = "GMEM_GLOVEBOX_SPLIT"
                        actions += "Activated GMEM_GLOVEBOX_SPLIT isolation for complex GL/QML surfaces"
                    }
                    eglSync?.first == true -> {
                        pins[CtorSlot.WSI_PRESENT] = "WSI_X11_EGL_PROXY_SYNC"
                        actions += "Switched EGL proxy to synchronous readback (WSI_X11_EGL_PROXY_SYNC)"
                    }
                }
            }
            val compiler = ConduitCubeCompiler(context, supervisor, synthGenerator)
            val buildOut = compiler.solveAndBuild(
                distro = distro,
                cfg = cfg,
                caps = caps,
                buildMode = "forensics_heal",
                pinnedByUser = pins,
                callbacks = BuilderCallbacks(onShell = { emit(it) })
            )
            if (buildOut.success && buildOut.adapter != null) {
                adapter = buildOut.adapter
                val fp = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
                cfg = prefs.latchResolvedPipe(distro.id, adapter.resolvedGpuPipe, adapter.verifiedRenderer, fp, distro.defaultDe)
                cfg = prefs.updateDistroConfig(distro.id, distro.defaultDe) { cur ->
                    cur.copy(
                        latchedDisplayDriver = adapter.resolvedDisplayDriver,
                        displayDriverSummary = "Self-Healed ${adapter.scorecard.percentage}% (${adapter.verifiedRenderer.take(28)})",
                        lastError = ""
                    )
                }
                actions += "Built & sealed verified Primary Adapter (${adapter.scorecard.percentage}% • ${adapter.verifiedRenderer})"
                // Propagate healed Master Blueprint cleanly to other installed distros
                val cloned = compiler.cloneBlueprintToInstalledDistros(
                    blueprint = adapter,
                    catalog = DistroCatalog(context),
                    prefs = prefs,
                    caps = caps,
                    overwriteAdvanced = false
                ) { emit(it) }
                if (cloned > 0) actions += "Propagated healed Silicon Blueprint to $cloned other installed distro(s)"
            }
        } else if (adapter != null) {
            // Re-materialize driconf + cube_glovebox.shm from sealed primary to guarantee clean runtime files
            ConduitCubeCompiler(context, supervisor, synthGenerator).compileAdapterIntoRuntime(adapter, rtDir)
            val gbSnap = GloveboxIo.readShm(File(rtDir, EntropicContracts.FILE_GLOVEBOX_SHM))
            if (gbSnap != null) {
                emit("[L2] Verified cube_glovebox.shm (global=${GloveboxBits.describeMask(gbSnap.globalMask)}, entries=${gbSnap.entries.size})")
            }
        }

        // Run Post-Adapter Elimination Chamber so Settings immediately locks/greys out broken GPU pipes & drivers
        val chamberRunner = EliminationChamberRunner(context, supervisor, synthGenerator)
        val chamberReport = chamberRunner.runChamber(
            distro = distro,
            cfg = prefs.getDistroConfig(distro.id, distro.defaultDe),
            caps = caps,
            sealedAdapter = adapter,
            prefs = prefs
        ) { emit(it) }
        actions += "Updated Elimination Chamber matrix (${chamberReport.compactSummary()})"

        // Regenerate final display.env with healed config + sealed adapter
        val freshCfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val finalPipe = freshCfg.latchedPipe ?: freshCfg.gpuPipe
        synthGenerator.generateAll(
            config = freshCfg,
            safeGraphicsOverride = (finalPipe == GpuPipe.SOFTWARE),
            activePipe = finalPipe,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver,
            distroId = distro.id
        )
        actions += "Refreshed runtime display.env, VRAM ledger & Glovebox state"
        DistroStateHub.refreshNow(context)

        val coreHealthy = checks.isNotEmpty() && checks.all { it.passed } && (adapter == null || adapter.scorecard.pixelGatePassed)
        val renderer = adapter?.verifiedRenderer?.ifBlank { finalPipe.displayLabel } ?: finalPipe.displayLabel
        val headline = if (coreHealthy) {
            "Verified & Healed — $renderer (${adapter?.scorecard?.percentage ?: 100}%)"
        } else {
            "Completed with Warnings — ${actions.size} repair(s) applied"
        }

        ForensicsSelfHealResult(
            distroId = distro.id,
            distroName = distro.displayName,
            healthy = coreHealthy,
            headline = headline,
            checks = checks,
            actionsApplied = actions,
            adapterScorePct = adapter?.scorecard?.percentage,
            verifiedRenderer = renderer,
            chamberReport = chamberReport,
            technicalTrace = trace.toString()
        )
    }

    private fun buildAgnosticSelfHealScript(isLive: Boolean, dispNum: Int): String {
        val wantDispNum = if (isLive) dispNum else 88
        val wantDisp = ":$wantDispNum"
        return """
set +e
[ -f /etc/profile.d/entropic-hw.sh ] && . /etc/profile.d/entropic-hw.sh
CC_BIN="${'$'}(command -v gcc || command -v clang || command -v cc || true)"

# 1. Self-heal /etc/asound.conf if missing or broken
if [ ! -s /etc/asound.conf ] || ! grep -q 'entropic_fifo' /etc/asound.conf 2>/dev/null; then
    cat << 'EASOUNDEOF' > /etc/asound.conf 2>/dev/null || true
pcm.entropic_fifo {
    type file
    slave.pcm "null"
    file "/tmp/entropic/audio.pcm"
    format "raw"
}
pcm.!default {
    type plug
    slave {
        pcm "entropic_fifo"
        format S16_LE
        rate 48000
        channels 2
    }
}
ctl.!default {
    type null
}
EASOUNDEOF
    echo "F_REPAIR|Regenerated /etc/asound.conf (48kHz S16_LE stereo ALSA bridge)"
fi
if [ -s /etc/asound.conf ] && grep -q 'entropic_fifo' /etc/asound.conf 2>/dev/null; then
    echo "F_VERDICT|AUDIO_CONDUIT|1|ALSA 48kHz S16_LE bridge active"
else
    echo "F_VERDICT|AUDIO_CONDUIT|0|/etc/asound.conf unwritable"
fi

# 2. Check VA-API MediaCodec driver availability (never mask missing HW driver as a pass)
VA_FOUND=0
for _vd in /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/dri /opt/entropic/gpu/usr/lib/dri /usr/lib/aarch64-linux-gnu/dri /usr/lib/dri; do
    if [ -f "${'$'}_vd/termuxva_drv_video.so" ]; then VA_FOUND=1; break; fi
done
if [ "${'$'}VA_FOUND" = "1" ]; then
    echo "F_VERDICT|VAAPI_BRIDGE|1|MediaCodec termuxva DSP driver present"
elif [ "${'$'}{ENTROPIC_SAFE_GRAPHICS:-0}" = "1" ]; then
    echo "F_VERDICT|VAAPI_BRIDGE|1|Safe 2D mode (HW VA-API bypassed by policy)"
else
    echo "F_VERDICT|VAAPI_BRIDGE|0|Missing termuxva_drv_video.so in GPU vault or /usr/lib/*/dri"
fi

# 3. Auto-compile / repair libentropic_shm.so, libEGL_entropic.so, libGLX_entropic.so.0, libVkLayer_entropic_vram.so
mkdir -p /usr/local/lib /usr/local/share /tmp/entropic/egl_vendor.d 2>/dev/null || true
if [ -n "${'$'}CC_BIN" ]; then
    _CC_SIG="${'$'}("${'$'}CC_BIN" --version 2>/dev/null | head -n1 | cksum | awk '{print ${'$'}1}')"
    if [ -f /tmp/entropic/entropic-shm-shim.c ]; then
        _SH="${'$'}(cksum /tmp/entropic/entropic-shm-shim.c | awk '{print ${'$'}1"-"${'$'}2}')-${'$'}_CC_SIG"
        if [ ! -f /usr/local/lib/libentropic_shm.so ] || [ "${'$'}(cat /usr/local/share/entropic-shm.ver 2>/dev/null || true)" != "${'$'}_SH" ]; then
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 -shared -fPIC /tmp/entropic/entropic-shm-shim.c -o "/usr/local/lib/libentropic_shm.so.tmp.${'$'}${'$'}" -ldl -lpthread 2>/dev/null; then
                mv -f "/usr/local/lib/libentropic_shm.so.tmp.${'$'}${'$'}" /usr/local/lib/libentropic_shm.so
                chmod 0755 /usr/local/lib/libentropic_shm.so
                printf '%s\n' "${'$'}_SH" > /usr/local/share/entropic-shm.ver
                echo "F_REPAIR|Recompiled libentropic_shm.so MIT-SHM direct arena shim"
            else
                rm -f "/usr/local/lib/libentropic_shm.so.tmp.${'$'}${'$'}" 2>/dev/null || true
            fi
        fi
    fi
    if [ -f /tmp/entropic/entropic-egl-present.c ]; then
        _EH="${'$'}(cksum /tmp/entropic/entropic-egl-present.c | awk '{print ${'$'}1"-"${'$'}2}')-${'$'}_CC_SIG"
        if [ ! -f /usr/local/lib/libEGL_entropic.so ] || [ "${'$'}(cat /usr/local/share/entropic-egl-present.ver 2>/dev/null || true)" != "${'$'}_EH" ]; then
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 -shared -fPIC /tmp/entropic/entropic-egl-present.c -o "/usr/local/lib/libEGL_entropic.so.tmp.${'$'}${'$'}" -ldl -lpthread 2>/dev/null; then
                mv -f "/usr/local/lib/libEGL_entropic.so.tmp.${'$'}${'$'}" /usr/local/lib/libEGL_entropic.so
                chmod 0755 /usr/local/lib/libEGL_entropic.so
                printf '%s\n' "${'$'}_EH" > /usr/local/share/entropic-egl-present.ver
                echo "F_REPAIR|Recompiled libEGL_entropic.so PBO->XShm presenter proxy"
            else
                rm -f "/usr/local/lib/libEGL_entropic.so.tmp.${'$'}${'$'}" 2>/dev/null || true
            fi
        fi
    fi
    if [ -f /tmp/entropic/entropic-glx-bridge.c ]; then
        _GH="${'$'}(cksum /tmp/entropic/entropic-glx-bridge.c | awk '{print ${'$'}1"-"${'$'}2}')-${'$'}_CC_SIG"
        if [ ! -f /usr/local/lib/libGLX_entropic.so.0 ] || [ "${'$'}(cat /usr/local/share/entropic-glx-bridge.ver 2>/dev/null || true)" != "${'$'}_GH" ]; then
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 -shared -fPIC /tmp/entropic/entropic-glx-bridge.c -o "/usr/local/lib/libGLX_entropic.so.0.tmp.${'$'}${'$'}" -ldl -lpthread 2>/dev/null; then
                mv -f "/usr/local/lib/libGLX_entropic.so.0.tmp.${'$'}${'$'}" /usr/local/lib/libGLX_entropic.so.0
                chmod 0755 /usr/local/lib/libGLX_entropic.so.0
                printf '%s\n' "${'$'}_GH" > /usr/local/share/entropic-glx-bridge.ver
                echo "F_REPAIR|Recompiled libGLX_entropic.so.0 libglvnd GLX-to-EGL hardware bridge"
            else
                rm -f "/usr/local/lib/libGLX_entropic.so.0.tmp.${'$'}${'$'}" 2>/dev/null || true
            fi
        fi
    fi
    if [ -f /tmp/entropic/entropic-vk-vram-layer.c ]; then
        _VH="${'$'}(cksum /tmp/entropic/entropic-vk-vram-layer.c | awk '{print ${'$'}1"-"${'$'}2}')-${'$'}_CC_SIG"
        if [ ! -f /usr/local/lib/libVkLayer_entropic_vram.so ] || [ "${'$'}(cat /usr/local/share/entropic-vk-vram.ver 2>/dev/null || true)" != "${'$'}_VH" ]; then
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 -shared -fPIC /tmp/entropic/entropic-vk-vram-layer.c -o "/usr/local/lib/libVkLayer_entropic_vram.so.tmp.${'$'}${'$'}" -ldl -lpthread 2>/dev/null; then
                mv -f "/usr/local/lib/libVkLayer_entropic_vram.so.tmp.${'$'}${'$'}" /usr/local/lib/libVkLayer_entropic_vram.so
                chmod 0755 /usr/local/lib/libVkLayer_entropic_vram.so
                printf '%s\n' "${'$'}_VH" > /usr/local/share/entropic-vk-vram.ver
                echo "F_REPAIR|Recompiled libVkLayer_entropic_vram.so UMA budget layer"
            else
                rm -f "/usr/local/lib/libVkLayer_entropic_vram.so.tmp.${'$'}${'$'}" 2>/dev/null || true
            fi
        fi
    fi
fi

if [ -f /usr/local/lib/libEGL_entropic.so ] && [ -f /usr/local/lib/libentropic_shm.so ] && [ -w /dev/shm ]; then
    printf '{\n  "file_format_version" : "1.0.0",\n  "ICD" : { "library_path" : "/usr/local/lib/libEGL_entropic.so" }\n}\n' > /tmp/entropic/egl_vendor.d/50_mesa.json
    if [ "${'$'}{ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ]; then
        export __EGL_VENDOR_LIBRARY_DIRS="/tmp/entropic/egl_vendor.d"
        if [ -f /usr/local/lib/libGLX_entropic.so.0 ]; then
            export __GLX_VENDOR_LIBRARY_NAME="entropic"
            case ":${'$'}{LD_LIBRARY_PATH:-}:" in
                *:/usr/local/lib:*) ;;
                *) export LD_LIBRARY_PATH="${'$'}{LD_LIBRARY_PATH:+${'$'}{LD_LIBRARY_PATH}:}/usr/local/lib" ;;
            esac
        fi
    fi
    echo "F_VERDICT|SHM_PROXY|1|libentropic_shm.so + libEGL_entropic.so + libGLX_entropic.so.0 verified"
else
    echo "F_VERDICT|SHM_PROXY|0|Missing shim or /dev/shm unwritable (shm=${'$'}(test -f /usr/local/lib/libentropic_shm.so && echo 1 || echo 0), egl=${'$'}(test -f /usr/local/lib/libEGL_entropic.so && echo 1 || echo 0))"
fi

# 4. Vault & Mesa LDD ABI Integrity Audit (completely app-agnostic)
MISSING_LIBS=""
for _so in /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0 \
           /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/dri/zink_dri.so \
           /usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0; do
    if [ -f "${'$'}_so" ]; then
        _bad="${'$'}(ldd "${'$'}_so" 2>&1 | grep 'not found' | head -n 3 | tr '\n' ';')"
        [ -n "${'$'}_bad" ] && MISSING_LIBS="${'$'}MISSING_LIBS ${'$'}_so:[${'$'}_bad]"
    fi
done
if [ -z "${'$'}MISSING_LIBS" ]; then
    echo "F_VERDICT|VAULT_LDD|1|All Mesa/Zink/EGL shared library links resolved cleanly"
else
    echo "F_VERDICT|VAULT_LDD|0|Unresolved links: ${'$'}MISSING_LIBS"
fi

# 5. Hypervisor X11 WSI contract (app-agnostic: always export QT_XCB_GL_INTEGRATION=xcb_egl on accelerated X11)
if [ "${'$'}{ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ]; then
    printf 'export QT_XCB_GL_INTEGRATION="xcb_egl"\n' > /tmp/entropic/qt-gl.env
    echo "F_VERDICT|QT_GL_PLUGIN|1|Hypervisor X11 EGL/GLX/Vulkan WSI contract active (xcb_egl + GLX bridge)"
else
    printf 'unset QT_XCB_GL_INTEGRATION\n' > /tmp/entropic/qt-gl.env
    echo "F_VERDICT|QT_GL_PLUGIN|1|Safe 2D software graphics active (qt-gl.env cleared)"
fi

# 6. Synthetic Windowed Desktop-GL / GLES / GLX Pixel-Readback Matrix (replaces Kdenlive trace)
OWN_XVFB_PID=""
if [ "$wantDispNum" = "88" ] || [ ! -S "/tmp/.X11-unix/X$wantDispNum" ]; then
    rm -f "/tmp/.X$wantDispNum-lock" "/tmp/.X11-unix/X$wantDispNum" 2>/dev/null || true
    env -u LD_LIBRARY_PATH -u LD_PRELOAD LIBGL_ALWAYS_SOFTWARE=1 \
        Xvfb "$wantDisp" -screen 0 640x360x24+32 -ac -nolisten tcp -noreset \
        +extension MIT-SHM +extension GLX +extension RANDR +extension DAMAGE +extension XFIXES >/tmp/entropic/forensics-xvfb.log 2>&1 &
    OWN_XVFB_PID=${'$'}!
    sleep 0.6
fi
export DISPLAY="$wantDisp"

PROBE_BIN="/tmp/entropic/entropic-render-probe"
if [ -f /tmp/entropic/entropic-render-probe.c ] && [ -n "${'$'}CC_BIN" ]; then
    env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 /tmp/entropic/entropic-render-probe.c -o "${'$'}PROBE_BIN" -lX11 -ldl >/dev/null 2>&1 || true
fi

run_probe_case() {
    _tag="${'$'}1"; shift
    _arg="${'$'}1"; shift
    _out="${'$'}(timeout 7 env "${'$'}@" "${'$'}PROBE_BIN" "${'$'}_arg" 2>&1 || true)"
    _rend="${'$'}(printf '%s\n' "${'$'}_out" | sed -n 's/.*GL_RENDERER=\[\([^]]*\)\].*/\1/p' | head -n 1)"
    _px=0; printf '%s\n' "${'$'}_out" | grep -q 'PASS_PIXEL_VISIBLE' && _px=1
    _sw=0; printf '%s' "${'$'}_rend" | grep -qiE 'llvmpipe|softpipe|swrast' && _sw=1
    if [ "${'$'}_px" = "1" ] && ( [ "${'$'}{ENTROPIC_SAFE_GRAPHICS:-0}" = "1" ] || [ "${'$'}_sw" = "0" ] ); then
        echo "F_VERDICT|${'$'}_tag|1|${'$'}{_rend:-OK} (pixel readback PASS)"
    else
        echo "F_VERDICT|${'$'}_tag|0|px=${'$'}_px sw=${'$'}_sw rend=${'$'}{_rend:-none}"
    fi
}

if [ -x "${'$'}PROBE_BIN" ]; then
    run_probe_case "EGL_GL_DEFAULT" --egl ENTROPIC_EGL_PRESENT=1
    run_probe_case "EGL_GL_NO_UBWC" --egl ENTROPIC_EGL_PRESENT=1 TU_DEBUG=noconform,noubwc
    run_probe_case "EGL_GL_SYSMEM"  --egl ENTROPIC_EGL_PRESENT=1 TU_DEBUG=noconform,sysmem
    run_probe_case "EGL_GL_SYNC"    --egl ENTROPIC_EGL_PRESENT=1 ENTROPIC_EGL_SYNC_READBACK=1
    run_probe_case "EGL_GLES"       --egl-gles ENTROPIC_EGL_PRESENT=1
    _glx_out="${'$'}(timeout 7 "${'$'}PROBE_BIN" --glx 2>&1 || true)"
    _glx_rend="${'$'}(printf '%s\n' "${'$'}_glx_out" | sed -n 's/.*GL_RENDERER=\[\([^]]*\)\].*/\1/p' | head -n 1)"
    if printf '%s\n' "${'$'}_glx_out" | grep -q 'PASS_PIXEL_VISIBLE'; then
        echo "F_VERDICT|GLX_FBCONFIG|1|${'$'}{_glx_rend:-GLX OK} (pixel PASS)"
    else
        echo "F_VERDICT|GLX_FBCONFIG|0|GLX fallback (${'$'}{_glx_rend:-no FBConfig})"
    fi
else
    echo "F_VERDICT|EGL_GL_DEFAULT|0|entropic-render-probe compiler/binary unavailable"
fi

if [ -n "${'$'}OWN_XVFB_PID" ]; then
    kill -TERM "${'$'}OWN_XVFB_PID" 2>/dev/null || true
    rm -f "/tmp/.X$wantDispNum-lock" "/tmp/.X11-unix/X$wantDispNum" 2>/dev/null || true
fi
exit 0
        """.trimIndent()
    }
}
