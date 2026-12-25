@file:Suppress("DEPRECATION")
package com.entropic.linux.runtime

import android.content.Context
import android.os.Build
import android.os.Environment
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RenderForensicsReport(
    val distroId: String,
    val reportText: String,
    val savedFile: File?
)

/**
 * Bottom-to-Top GPU, Display, WSI, Pixel-Readback & Kdenlive Forensics Runner.
 * Captures every layer from Android Silicon/Vulkan/Wayland caps down through
 * vram_ledger.shm, GPU vault ldd links, live X11 pixel-readback matrix across
 * 6 env permutations, and a bounded live Kdenlive Qt6/RHI/EGL trace.
 */
class RenderForensicsRunner(
    private val context: Context,
    private val supervisor: ContainerSupervisor,
    private val prefs: PrefsStore,
    private val synthGenerator: SynthProcGenerator
) {

    suspend fun capture(
        distro: DistroDefinition,
        onProgress: (String) -> Unit
    ): RenderForensicsReport = withContext(Dispatchers.IO) {
        val out = StringBuilder(65536)
        fun emit(line: String) {
            out.appendLine(line)
            onProgress(line)
        }

        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val caps = HardwareProbe(context).probe()
        val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
        val resolvedDriver = if (cfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            cfg.displayDriver
        } else {
            cfg.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
        }
        val forceSw = resolvedDriver == com.entropic.linux.data.DisplayDriver.X11_SW_HWC ||
            resolvedDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR
        val activePipe = if (forceSw) GpuPipe.SOFTWARE else (cfg.latchedPipe ?: cfg.gpuPipe)
        val rootfs = EntropicContracts.distroBaseDir(context, distro.id)
        val isLive = EntropicContracts.isDistroLive(context, distro.id)
        val dispNum = EntropicContracts.nodeDisplayNum(distro.id)
        val nodeRt = EntropicContracts.nodeRuntimeDir(context, distro.id)
        val rtDir = if (nodeRt.isDirectory && nodeRt.listFiles()?.isNotEmpty() == true) {
            nodeRt
        } else {
            EntropicContracts.entropicRuntimeDir(context)
        }

        emit("================================================================")
        emit("ENTROPIC LINUX — BOTTOM-TO-TOP GPU & RENDER FORENSICS REPORT")
        emit("Timestamp: $ts")
        emit("================================================================")

        // L0: Host Silicon, Wayland/Vulkan Caps, & Config
        val wlLoaded = EntropicWlNative.ensureLoaded()
        val wlVkCaps = if (wlLoaded) runCatching { EntropicWlNative.nativeProbeCapabilities() }.getOrDefault(-1) else -1
        val hwcLoaded = EntropicHwcNative.ensureLoaded()
        val vramPlan = VramBudgetPolicy.resolvePlan(
            caps, distro, cfg, activePipe,
            cfg.latchedDisplayDriver ?: cfg.displayDriver
        )

        emit("\n--- [L0] HOST SILICON, VULKAN/WAYLAND CAPS & DISTRO CONFIG ---")
        emit("Device: ${caps.manufacturer} ${caps.model} | Android ${Build.VERSION.RELEASE} (SDK ${caps.apiLevel}) | OEM=${caps.oemProfile}")
        emit("RAM: ${"%.2f".format(Locale.US, caps.totalRamGb)}GB total / ${"%.2f".format(Locale.US, caps.availRamGb)}GB free | CPUs=${caps.totalCpuCount} (perf=${caps.perfCoreMask})")
        emit("GPU Node: kgslExists=${caps.kgslExists} kgslRw=${caps.kgslRw} maliRw=${caps.maliRw} vk11=${caps.hasVulkan11}(${caps.vulkanVersionHex}) detail=${caps.socGpuDetail}")
        emit("Host Bridges: hwcLoaded=$hwcLoaded wlLoaded=$wlLoaded wlVkCaps=0x${if (wlVkCaps >= 0) wlVkCaps.toString(16) else "ERR"} (vk=${(wlVkCaps and 1) != 0} dmabuf_ahb=${(wlVkCaps and 2) != 0} drm_mod=${(wlVkCaps and 4) != 0})")
        emit("Distro: id=${distro.id} (${distro.displayName}) abi=${distro.mesaAbiKey} init=${distro.initSystem} libc=${distro.libc} live=$isLive DISPLAY=:$dispNum")
        emit("Config: pipe=${cfg.gpuPipe.wireValue} latched=${cfg.latchedPipe?.wireValue} driver=${cfg.displayDriver.wireValue} latchedDriver=${cfg.latchedDisplayDriver?.wireValue}")
        emit("Config2: guiTier=${cfg.guiTier.wireValue} wmSafe=${cfg.guiWmSafe} geom=${cfg.displayWidth}x${cfg.displayHeight}@${cfg.displayDpi}dpi vaapi=${cfg.vaapiEnabled}")
        emit("VRAM Plan: req=${cfg.vramBudgetMb}MB resolved=${vramPlan.resolvedVramMb}MB maxSafe=${vramPlan.maxSafeVramMb}MB enforcement=${cfg.vramEnforcement.wireValue}")
        emit("LastError: ${cfg.lastError.ifBlank { "(none)" }}")

        // L1: Runtime Files, VRAM Ledger Binary Decode, & Logs
        emit("\n--- [L1] RUNTIME FILES, VRAM LEDGER & BRIDGE LOGS ---")
        dumpFile(out, "display.env", File(rtDir, "display.env"), 80)
        dumpFile(out, "qt-gl.env", File(rtDir, "qt-gl.env"), 20)
        dumpFile(out, "drirc", File(rtDir, "driconf/00-entropic.conf"), 30)
        dumpVramLedger(out, File(rtDir, "vram_ledger.shm"))
        dumpFile(out, "presentd.log (tail)", File(rtDir, "presentd.log"), 30, tail = true)
        dumpFile(out, "wl-presentd.log (tail)", File(rtDir, "wl-presentd.log"), 30, tail = true)
        dumpFile(out, "wl-build.log", File(rtDir, "wl-build.log"), 20)
        dumpFile(out, "wayland-apps.log (tail)", File(rtDir, "wayland-apps.log"), 25, tail = true)
        dumpFile(out, "hwc-trace.log (tail)", File(rtDir, "hwc-trace.log"), 30, tail = true)
        dumpFile(out, "wayland-session.log (tail)", File(rtDir, "wayland-session.log"), 25, tail = true)
        dumpFile(out, "xwayland.log (tail)", File(rtDir, "xwayland.log"), 25, tail = true)
        dumpFile(out, "xvfb.log (tail)", File(rtDir, "xvfb.log"), 20, tail = true)
        dumpFile(out, "shm-build.log", File(rtDir, "shm-build.log"), 20)
        dumpFile(out, "v4l2-build.log", File(rtDir, "v4l2-build.log"), 20)
        dumpFile(out, "egl-present-build.log", File(rtDir, "egl-present-build.log"), 20)
        val primaryAd = com.entropic.linux.conduit.ConduitAdapterStore.loadPrimary(context, distro.id)
        if (primaryAd != null) {
            emit("[conduit-adapter.json] score=${primaryAd.scorecard.actualTotal}/${primaryAd.scorecard.potentialTotal} (${primaryAd.scorecard.percentage}%) mode=${primaryAd.buildMode} pipe=${primaryAd.resolvedGpuPipe.wireValue} driver=${primaryAd.resolvedDisplayDriver.wireValue} renderer=${primaryAd.verifiedRenderer}")
            emit("  silicon: ${primaryAd.silicon.compactSummary()}")
            emit("  slots: ${primaryAd.chosenRecipeIds.entries.joinToString { "${it.key.shortTag}=${it.value}" }}")
        } else {
            emit("[conduit-adapter.json] (not built yet)")
        }
        val gbSnap = com.entropic.linux.conduit.GloveboxIo.readShm(File(rtDir, EntropicContracts.FILE_GLOVEBOX_SHM))
        if (gbSnap != null) {
            emit("[cube_glovebox.shm] global=${com.entropic.linux.conduit.GloveboxBits.describeMask(gbSnap.globalMask)} active=${gbSnap.activeQuarantines} entries=${gbSnap.entries.size}")
            gbSnap.entries.forEach { e ->
                emit("  quarantine: comm=${e.commName} policy=${com.entropic.linux.conduit.GloveboxBits.describeMask(e.policyMask)} faults=${e.faultCount}(0x${e.faultMask.toString(16)})")
            }
        } else {
            emit("[cube_glovebox.shm] (absent)")
        }

        if (!rootfs.isDirectory) {
            emit("\n[ERR] Rootfs directory missing: ${rootfs.absolutePath}")
            return@withContext finalizeReport(distro.id, out.toString())
        }

        // Stage entropic-render-probe.c into the target runtime dir so PRoot sees it at /tmp/entropic/
        val stageRt = if (isLive) nodeRt.apply { mkdirs() } else EntropicContracts.entropicRuntimeDir(context).apply { mkdirs() }
        val probeSrc = File(stageRt, "entropic-render-probe.c")
        runCatching {
            context.assets.open("scripts/entropic-render-probe.c").use { inp ->
                probeSrc.outputStream().use { fos -> inp.copyTo(fos) }
            }
        }.onFailure { err ->
            emit("[WARN] Failed staging entropic-render-probe.c: ${err.message}")
        }
        val eglProxySrc = File(stageRt, "entropic-egl-present.c")
        runCatching {
            context.assets.open("scripts/entropic-egl-present.c").use { inp ->
                eglProxySrc.outputStream().use { fos -> inp.copyTo(fos) }
            }
        }

        val synth = synthGenerator.generateAll(
            config = cfg,
            safeGraphicsOverride = (activePipe == GpuPipe.SOFTWARE),
            activePipe = activePipe,
            abiKey = distro.mesaAbiKey,
            caps = caps,
            ladderResolver = supervisor.ladderResolver,
            distroId = if (isLive) distro.id else null
        )

        val guestScript = buildGuestForensicsScript(isLive, dispNum)
        emit("\n--- [L2-L4] GUEST VAULT, PIXEL-READBACK MATRIX & KDENLIVE TRACE ---")
        emit("[FORENSICS] Launching in-guest bottom-to-top probe (liveHydrant=$isLive, pipe=${activePipe.wireValue})...")

        val res = runCatching {
            supervisor.runHeadlessCommand(
                distroId = distro.id,
                rootfsDir = rootfs,
                engine = RuntimeEngine.PROOT,
                synth = synth,
                extraEnv = mapOf("ENTROPIC_FORENSICS" to "1"),
                command = listOf("/bin/sh", "-c", guestScript),
                workDir = "/root",
                activePipe = activePipe,
                abiKey = distro.mesaAbiKey,
                prootNoSeccomp = cfg.prootNoSeccomp
            ) { line ->
                emit(line)
            }
        }.getOrElse { err ->
            emit("[FORENSICS:ERR] Guest command exception: ${err.message}")
            null
        }
        emit("\n[FORENSICS] Completed (exit=${res?.exitCode ?: -1})")
        finalizeReport(distro.id, out.toString())
    }

    private fun buildGuestForensicsScript(isLive: Boolean, dispNum: Int): String {
        val wantDispNum = if (isLive) dispNum else 88
        val wantDisp = ":$wantDispNum"
        return """
set +e
[ -f /etc/profile.d/entropic-hw.sh ] && . /etc/profile.d/entropic-hw.sh

echo "=== [L2] ENV & PROFILES ==="
env | grep -E 'DISPLAY|WAYLAND|XDG|MESA|GALLIUM|VK_|LIBGL|EGL|QT_|GDK_|GSK_|LD_PRELOAD|LD_LIBRARY_PATH|ENTROPIC|SDL_|AUDIO|TU_|ZINK|FD_' | sort
echo "--- /etc/profile.d/entropic-hw.sh ---"
cat /etc/profile.d/entropic-hw.sh 2>/dev/null | head -n 80
echo "--- /etc/asound.conf ---"
cat /etc/asound.conf 2>/dev/null

echo ""
echo "=== [L2] GPU VAULT & ICDs ==="
ls -la /opt/entropic/gpu/usr/lib/aarch64-linux-gnu 2>/dev/null | head -n 40
ls -la /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/dri 2>/dev/null | head -n 30
for j in /tmp/entropic/egl_vendor.d/*.json /opt/entropic/gpu/usr/share/vulkan/icd.d/*.json /opt/entropic/gpu/usr/share/glvnd/egl_vendor.d/*.json /tmp/entropic/vk_layers/*.json; do
    [ -f "${'$'}j" ] && { echo "--- ${'$'}j ---"; cat "${'$'}j"; }
done

echo ""
echo "=== [L2] LDD AUDIT (kdenlive / Qt6 EGL / Mesa) ==="
KBIN="${'$'}(command -v kdenlive 2>/dev/null || true)"
echo "kdenlive=${'$'}{KBIN:-NOT_INSTALLED}"
if [ -n "${'$'}KBIN" ]; then
    ldd "${'$'}KBIN" 2>&1 | grep -iE 'not found|/opt/entropic|libEGL|libGL|libvulkan|libLLVM|libstdc|libmlt|libQt6Gui' | head -n 30
fi
for so in /usr/lib/aarch64-linux-gnu/qt6/plugins/xcbglintegrations/libqxcb-egl-integration.so \
          /usr/lib/aarch64-linux-gnu/qt6/plugins/xcbglintegrations/libqxcb-glx-integration.so \
          /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0 \
          /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/dri/zink_dri.so \
          /usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0 \
          /usr/lib/aarch64-linux-gnu/dri/zink_dri.so; do
    if [ -f "${'$'}so" ]; then
        echo "--- ldd ${'$'}so (missing or vault) ---"
        ldd "${'$'}so" 2>&1 | grep -iE 'not found|/opt/entropic|libgallium|libglapi|libdrm|libvulkan' | head -n 15
    fi
done

echo ""
echo "=== [L2] VULKAN / EGL / GLX INFO ==="
VK_LOADER_DEBUG=error vulkaninfo --summary 2>&1 | head -n 35

OWN_XVFB_PID=""
if [ "$wantDispNum" = "88" ] || [ ! -S "/tmp/.X11-unix/X$wantDispNum" ]; then
    rm -f "/tmp/.X$wantDispNum-lock" "/tmp/.X11-unix/X$wantDispNum" 2>/dev/null || true
    echo "[FORENSICS] Starting temporary Xvfb $wantDisp for isolated pixel probe..."
    env -u LD_LIBRARY_PATH -u LD_PRELOAD LIBGL_ALWAYS_SOFTWARE=1 \
        Xvfb "$wantDisp" -screen 0 1280x720x24+32 -ac -nolisten tcp -noreset \
        +extension MIT-SHM +extension GLX +extension RANDR +extension DAMAGE +extension XFIXES >/tmp/entropic/forensics-xvfb.log 2>&1 &
    OWN_XVFB_PID=${'$'}!
    sleep 1
fi
export DISPLAY="$wantDisp"

CC_BIN="${'$'}(command -v gcc || command -v clang || command -v cc || true)"
if [ -f /tmp/entropic/entropic-egl-present.c ] && [ -n "${'$'}CC_BIN" ]; then
    _EH="${'$'}(cksum /tmp/entropic/entropic-egl-present.c | awk '{print ${'$'}1"-"${'$'}2}')"
    if [ ! -f /usr/local/lib/libEGL_entropic.so ] || [ "${'$'}(cat /usr/local/share/entropic-egl-present.ver 2>/dev/null || true)" != "${'$'}_EH" ]; then
        mkdir -p /usr/local/lib /usr/local/share
        if env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 -shared -fPIC -Wall -Wextra /tmp/entropic/entropic-egl-present.c -o /usr/local/lib/libEGL_entropic.so.tmp -ldl -lpthread 2>&1; then
            mv -f /usr/local/lib/libEGL_entropic.so.tmp /usr/local/lib/libEGL_entropic.so
            chmod 0755 /usr/local/lib/libEGL_entropic.so
            printf '%s\n' "${'$'}_EH" > /usr/local/share/entropic-egl-present.ver
        else
            rm -f /usr/local/lib/libEGL_entropic.so.tmp 2>/dev/null || true
        fi
    fi
    if [ "${'$'}{ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ] && [ -f /usr/local/lib/libEGL_entropic.so ]; then
        mkdir -p /tmp/entropic/egl_vendor.d
        printf '{\n    "file_format_version" : "1.0.0",\n    "ICD" : {\n        "library_path" : "/usr/local/lib/libEGL_entropic.so"\n    }\n}\n' > /tmp/entropic/egl_vendor.d/50_mesa.json
        export __EGL_VENDOR_LIBRARY_DIRS="/tmp/entropic/egl_vendor.d"
    fi
fi

echo "--- eglinfo -p x11 -B ---"
eglinfo -p x11 -B 2>&1 | head -n 35
echo "--- glxinfo -B ---"
glxinfo -B 2>&1 | head -n 35

echo ""
echo "=== [L3] LIVE PIXEL-READBACK MATRIX (entropic-render-probe) ==="
PROBE_BIN="/tmp/entropic/entropic-render-probe"
PROBE_SRC="/tmp/entropic/entropic-render-probe.c"
if [ -f "${'$'}PROBE_SRC" ] && [ -n "${'$'}CC_BIN" ]; then
    if env -u LD_LIBRARY_PATH -u LD_PRELOAD "${'$'}CC_BIN" -O2 "${'$'}PROBE_SRC" -o "${'$'}PROBE_BIN" -lX11 -ldl 2>&1; then
        chmod 0755 "${'$'}PROBE_BIN"
        echo "--- [X11 INFO & CPU CONTROL] ---"
        "${'$'}PROBE_BIN" --info 2>&1

        echo "--- [COMBO A] Current Turnip+Zink env (EGL Desktop GL via libEGL_entropic) ---"
        timeout 8 "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO A0] Baseline WITHOUT proxy (ENTROPIC_EGL_PRESENT=0) ---"
        timeout 8 env ENTROPIC_EGL_PRESENT=0 "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO B] WITHOUT MESA_VK_WSI_DEBUG=sw (EGL Desktop GL) ---"
        timeout 8 env -u MESA_VK_WSI_DEBUG "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO C] WITHOUT LD_PRELOAD (isolates shm/v4l2 shims) ---"
        timeout 8 env -u LD_PRELOAD "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO D] WSI=immediate + mesa_glthread=false + no VRAM layer ---"
        timeout 8 env -u ENABLE_ENTROPIC_VRAM DISABLE_ENTROPIC_VRAM=1 MESA_VK_WSI_PRESENT_MODE=immediate mesa_glthread=false "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO E] EGL OpenGL ES 2/3 (current env) ---"
        timeout 8 "${'$'}PROBE_BIN" --egl-gles 2>&1

        echo "--- [COMBO F] GLX (current env vs unset LIBGL_DRI3_DISABLE) ---"
        timeout 8 "${'$'}PROBE_BIN" --glx 2>&1
        timeout 8 env -u LIBGL_DRI3_DISABLE "${'$'}PROBE_BIN" --glx 2>&1

        echo "--- [COMBO G] Turnip+Zink WITHOUT Samsung UBWC hint (TU_DEBUG=noconform,noubwc,sysmem) ---"
        timeout 8 env -u FD_DEV_FEATURES TU_DEBUG=noconform,noubwc,sysmem "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO H] Direct KGSL Freedreno (GALLIUM_DRIVER=freedreno, MESA_LOADER_DRIVER_OVERRIDE=kgsl) ---"
        timeout 8 env MESA_LOADER_DRIVER_OVERRIDE=kgsl GALLIUM_DRIVER=freedreno "${'$'}PROBE_BIN" --egl 2>&1

        echo "--- [COMBO I] System Mesa 25 (no /opt/entropic/gpu LD_LIBRARY_PATH, still Turnip Vulkan ICD) ---"
        timeout 8 env -u LD_LIBRARY_PATH -u LIBGL_DRIVERS_PATH -u __EGL_VENDOR_LIBRARY_DIRS "${'$'}PROBE_BIN" --egl 2>&1
    else
        echo "[ERR] Failed compiling entropic-render-probe.c"
    fi
else
    echo "[WARN] Missing compiler (${'$'}CC_BIN) or ${'$'}PROBE_SRC"
fi

echo ""
echo "=== [L4] BOUNDED KDENLIVE QT6/RHI/BACKINGSTORE TRACE (22s) ==="
if [ -n "${'$'}KBIN" ]; then
    timeout -s INT 22 env \
        QT_LOGGING_RULES="qt.qpa.gl=true;qt.qpa.xcb=true;qt.rhi.*=true;qt.scenegraph.*=true;qt.qpa.backingstore=true" \
        EGL_LOG_LEVEL=debug MESA_DEBUG=1 VK_LOADER_DEBUG=error \
        "${'$'}KBIN" 2>&1 | grep -vE 'plugin not available:|QML Image: Failed to get image|udisks2: Failed enumerating' | head -n 180
    echo "[KDENLIVE_RC=${'$'}?]"
else
    echo "kdenlive not installed in this distro."
fi

if [ -n "${'$'}OWN_XVFB_PID" ]; then
    kill -TERM "${'$'}OWN_XVFB_PID" 2>/dev/null || true
fi
exit 0
        """.trimIndent()
    }

    private fun dumpFile(out: StringBuilder, label: String, file: File, maxLines: Int, tail: Boolean = false) {
        if (!file.isFile) {
            out.appendLine("[$label] (missing)")
            return
        }
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        if (lines.isEmpty()) {
            out.appendLine("[$label] (empty, ${file.length()}B)")
            return
        }
        val slice = if (tail) lines.takeLast(maxLines) else lines.take(maxLines)
        out.appendLine("[$label] (${file.length()}B, showing ${slice.size}/${lines.size} lines):")
        slice.forEach { out.appendLine("  $it") }
    }

    private fun dumpVramLedger(out: StringBuilder, file: File) {
        if (!file.isFile || file.length() < 56L) {
            out.appendLine("[vram_ledger.shm] (missing or <56B, size=${if (file.isFile) file.length() else -1})")
            return
        }
        runCatching {
            val bytes = file.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.getInt(0)
            val pressure = bb.getInt(4)
            val capMb = bb.getLong(8) / (1024L * 1024L)
            val vkMb = bb.getLong(16) / (1024L * 1024L)
            val rawMb = bb.getLong(24) / (1024L * 1024L)
            val shadowMb = bb.getLong(32) / (1024L * 1024L)
            val dynMb = bb.getLong(40) / (1024L * 1024L)
            val ver = bb.getLong(48)
            out.appendLine("[vram_ledger.shm] size=${bytes.size}B magic=0x${magic.toString(16)} ver=$ver pressure=$pressure cap=${capMb}MB dyn=${dynMb}MB vk=${vkMb}MB raw=${rawMb}MB shadow=${shadowMb}MB")
            if (bytes.size >= 64 + 24) {
                val activeSlots = mutableListOf<String>()
                var off = 64
                var idx = 0
                while (off + 24 <= bytes.size && idx < 64) {
                    val pid = bb.getInt(off)
                    val pvk = bb.getLong(off + 8)
                    val praw = bb.getLong(off + 16)
                    if (pid > 0 || pvk > 0L || praw > 0L) {
                        activeSlots += "pid=$pid(vk=${pvk / (1024 * 1024)}MB,raw=${praw / (1024 * 1024)}MB)"
                    }
                    off += 24
                    idx++
                }
                if (activeSlots.isNotEmpty()) {
                    out.appendLine("  Active PID slots: ${activeSlots.joinToString(", ")}")
                }
            }
        }.onFailure { err ->
            out.appendLine("[vram_ledger.shm] decode error: ${err.message}")
        }
    }

    private fun finalizeReport(distroId: String, text: String): RenderForensicsReport {
        val fname = "entropic-render-forensics-${distroId}.txt"
        val saved = runCatching {
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dlDir != null && (dlDir.isDirectory || dlDir.mkdirs()) && dlDir.canWrite()) {
                File(dlDir, fname).apply { writeText(text) }
            } else {
                val fallback = File(context.getExternalFilesDir(null) ?: context.filesDir, fname)
                fallback.writeText(text)
                fallback
            }
        }.getOrNull()
        return RenderForensicsReport(distroId, text, saved)
    }
}
