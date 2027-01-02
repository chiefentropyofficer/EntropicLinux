package com.entropic.linux.runtime

import android.content.Context
import android.view.Surface
import com.entropic.linux.EntropicContracts
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

data class HwcStats(
    val frameSeq: Long,
    val fbWidth: Int,
    val fbHeight: Int,
    val refreshHz: Int,
    val transportMode: Int,
    val hwcMode: Int,
    val socketConnected: Boolean,
    val viewLeft: Float,
    val viewTop: Float,
    val viewWidth: Float,
    val viewHeight: Float,
    val cursorVisible: Boolean
) {
    fun transportBadge(): String = when (hwcMode) {
        EntropicHwcNative.HWC_MODE_VK_DMABUF -> "VK-DMABUF"
        EntropicHwcNative.HWC_MODE_ASURFACE -> if (transportMode == EntropicHwcNative.MODE_DMABUF_GPU) "HWC-DMA" else "HWC-AHB"
        EntropicHwcNative.HWC_MODE_ANW_DIRECT -> "ANW-NEON"
        else -> "HWC-INIT"
    }
}

data class DisplayStackReport(
    val ready: Boolean,
    val summary: String,
    val details: List<String>
)

/**
 * Direct-scanout HWC display bridge backed by libentropic_hwc.so.
 * Owns the native SCM_RIGHTS socket worker, dual-plane ASurfaceControl + AHardwareBuffer
 * presentation engine, Host Vulkan DMA-BUF blit bridge, and DPU hardware cursor plane.
 */
class EntropicDisplayBridge(private val context: Context) {

    private val statsScratch = LongArray(12)
    private val handleLock = ReentrantReadWriteLock()

    @Volatile private var nativeHandle: Long = 0L
    @Volatile private var currentHz: Int = 60
    @Volatile private var targetDistroId: String? = null
    @Volatile private var useWayland: Boolean = false
    private var attachedSurface: Surface? = null
    private var attachedSurfaceControl: Any? = null
    private var attachedWidth: Int = 0
    private var attachedHeight: Int = 0

    private fun activeRuntimeDir(): File {
        val id = targetDistroId
        return if (!id.isNullOrBlank()) {
            EntropicContracts.nodeRuntimeDir(context, id)
        } else {
            EntropicContracts.entropicRuntimeDir(context)
        }
    }

    val socketFile: File
        get() = File(activeRuntimeDir(), XlorieBridge.SOCKET_FILE_NAME)

    val stateHeaderFile: File
        get() = File(activeRuntimeDir(), XlorieBridge.STATE_HDR_FILE_NAME)

    val clipboardInFile: File
        get() = File(activeRuntimeDir(), "clipboard.in")

    val clipboardOutFile: File
        get() = File(activeRuntimeDir(), "clipboard.out")

    val typeTextInFile: File
        get() = File(activeRuntimeDir(), "typetext.in") // R14 (audit F-11/KB-3)

    fun isWaylandActive(): Boolean = useWayland

    /**
     * Unified direct-scanout HWC transport for ALL desktop lanes (X11_ZINK_HWC, X11_SW_HWC,
     * WAYLAND_SHM, WAYLAND_DMABUF). Guest entropic-wl-presentd speaks native Wayland (wayland-0)
     * to Linux clients and presents directly into libentropic_hwc.so (ASurfaceControl desktop_sc +
     * hardware DPU cursor_sc + Host Vulkan PKT_DMABUF_COMMIT + two-way clipboard).
     */
    fun setTargetDistro(distroId: String, wayland: Boolean = false) {
        val prevId = targetDistroId
        targetDistroId = distroId
        useWayland = wayland
        handleLock.read {
            val h = nativeHandle
            if (h != 0L && prevId != distroId) {
                EntropicHwcNative.nativeSwitchSocket(h, socketFile.absolutePath)
            }
        }
    }

    @Volatile
    private var cachedVramMb: Int = 512

    fun setVramBudgetMb(vramMb: Int) {
        cachedVramMb = vramMb.coerceIn(64, 4096)
    }

    fun start(initialRefreshHz: Int = HardwareProbe(context).queryNativeRefreshHz()) {
        currentHz = initialRefreshHz.coerceIn(30, 240)
        handleLock.write {
            if (nativeHandle != 0L) return
            if (!EntropicHwcNative.ensureLoaded()) return
            nativeHandle = EntropicHwcNative.nativeCreate(socketFile.absolutePath, currentHz)
        }
    }

    fun stop() {
        handleLock.write {
            val h = nativeHandle
            nativeHandle = 0L
            attachedSurface = null
            attachedSurfaceControl = null
            if (h != 0L) {
                EntropicHwcNative.nativeDestroy(h)
            }
        }
    }

    fun attachSurface(surface: Surface, surfaceControl: Any?, width: Int, height: Int, refreshHz: Int): Int {
        currentHz = refreshHz.coerceIn(30, 240)
        if (nativeHandle == 0L) start(currentHz)
        return handleLock.write {
            attachedSurface = surface
            attachedSurfaceControl = surfaceControl
            attachedWidth = width.coerceAtLeast(1)
            attachedHeight = height.coerceAtLeast(1)
            val h = nativeHandle
            if (h == 0L) return@write EntropicHwcNative.HWC_MODE_DETACHED
            EntropicHwcNative.nativeAttachSurface(h, surface, surfaceControl, attachedWidth, attachedHeight, currentHz)
        }
    }

    fun resizeSurface(width: Int, height: Int, refreshHz: Int = currentHz) {
        currentHz = refreshHz.coerceIn(30, 240)
        handleLock.write {
            attachedWidth = width.coerceAtLeast(1)
            attachedHeight = height.coerceAtLeast(1)
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeResizeSurface(h, attachedWidth, attachedHeight, currentHz)
            }
        }
    }

    fun detachSurface() {
        handleLock.write {
            attachedSurface = null
            attachedSurfaceControl = null
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeDetachSurface(h)
            }
        }
    }

    fun setPaused(paused: Boolean) {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSetPaused(h, paused)
            }
        }
    }

    fun moveCursor(fx: Int, fy: Int) {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeMoveCursor(h, fx, fy)
            }
        }
    }

    fun sendMouseMove(x: Int, y: Int) = moveCursor(x, y)

    fun sendMouseButton(button: Int, down: Boolean) {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_MOUSE_BUTTON, button, if (down) 1 else 0)
            }
        }
    }

    fun sendKeyEvent(x11Keycode: Int, down: Boolean) {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_KEY_EVENT, x11Keycode, if (down) 1 else 0)
            }
        }
    }

    fun requestFullRefresh() {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_FULL_REFRESH, 0, 0)
            }
        }
    }

    fun setHostRefreshHz(hz: Int) {
        currentHz = hz.coerceIn(30, 240)
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_SET_REFRESH_HZ, currentHz, 0)
            }
        }
    }

    fun setGuestCursorHidden(hidden: Boolean) {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_HIDE_CURSOR, if (hidden) 1 else 0, 0)
            }
        }
    }

    // 256KB clipboard file writes ran on the UI thread (every window-focus gain) — the
    // file half of the bridge now runs on a shared daemon IO thread, keeping write->notify
    // ordering; the native input notification stays on the caller's thread. Companion-
    // scoped: the bridge is recreated per DesktopActivity recreation, and an instance
    // executor leaked one idle daemon thread each time.
    private val clipboardIoExecutor = clipIoExecutor

    fun pushClipboardToLinux(text: String) {
        if (text.isEmpty()) return
        clipboardIoExecutor.execute {
            runCatching {
                val target = clipboardInFile
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "clipboard.in.tmp")
                // R14 (audit M-13/KB-7): the guest reads at most CLIP_MAX_BYTES = 256KiB of
                // BYTES; the old take(256*1024) counted CHARS, so a CJK clipboard could
                // hand the guest ~3x its cap and the guest's read truncated mid-UTF-8.
                // Truncate to bytes here, backing off to a codepoint boundary.
                val bytes = text.toByteArray(Charsets.UTF_8)
                var n = bytes.size.coerceAtMost(256 * 1024)
                while (n > 0 && (bytes[n - 1].toInt() and 0xC0) == 0x80) n-- // step over continuation bytes
                if (n > 0) tmp.writeBytes(bytes.copyOf(n))
                tmp.renameTo(target)
            }
            handleLock.read {
                val h = nativeHandle
                if (h != 0L) {
                    EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_CLIPBOARD_SYNC, 0, 0)
                }
            }
        }
    }

    /**
     * R14 (audit F-11/KB-3): type UTF-8 text that has no evdev mapping (CJK, emoji,
     * accented Latin) into the guest. The guest presentd consumes typetext.in on
     * IN_TYPE_TEXT and synthesizes XKB direct-Unicode keysyms — the channel the pure
     * ASCII key-event lane cannot express.
     */
    fun typeTextUtf8(text: String) {
        if (text.isEmpty()) return
        clipboardIoExecutor.execute {
            runCatching {
                val bytes = text.toByteArray(Charsets.UTF_8)
                var n = bytes.size.coerceAtMost(4095) // presentd reads at most 4096 bytes
                while (n > 0 && (bytes[n - 1].toInt() and 0xC0) == 0x80) n--
                if (n <= 0) return@execute
                val target = typeTextInFile
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "typetext.in.tmp")
                tmp.writeBytes(bytes.copyOf(n))
                tmp.renameTo(target)
            }
            handleLock.read {
                val h = nativeHandle
                if (h != 0L) {
                    EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_TYPE_TEXT, 0, 0)
                }
            }
        }
    }

    fun requestClipboardFromLinux() {
        handleLock.read {
            val h = nativeHandle
            if (h != 0L) {
                EntropicHwcNative.nativeSendInput(h, EntropicHwcNative.IN_CLIPBOARD_SYNC, 1, 0)
            }
        }
    }

    fun readLinuxClipboardText(): String? = runCatching {
        val f = clipboardOutFile
        if (!f.isFile || f.length() <= 0L) return@runCatching null
        f.readText(Charsets.UTF_8)
    }.getOrNull()

    fun readStats(): HwcStats {
        return handleLock.read {
            val h = nativeHandle
            if (h == 0L) {
                return@read HwcStats(
                    frameSeq = 0L,
                    fbWidth = 1280,
                    fbHeight = 720,
                    refreshHz = currentHz,
                    transportMode = EntropicHwcNative.MODE_SHM_DIRECT,
                    hwcMode = EntropicHwcNative.HWC_MODE_DETACHED,
                    socketConnected = false,
                    viewLeft = 0f,
                    viewTop = 0f,
                    viewWidth = 1f,
                    viewHeight = 1f,
                    cursorVisible = true
                )
            }
            synchronized(statsScratch) {
                EntropicHwcNative.nativePackStats(h, statsScratch)
                HwcStats(
                    frameSeq = statsScratch[0],
                    fbWidth = statsScratch[1].toInt().coerceAtLeast(1),
                    fbHeight = statsScratch[2].toInt().coerceAtLeast(1),
                    refreshHz = statsScratch[3].toInt().coerceIn(30, 240),
                    transportMode = statsScratch[4].toInt(),
                    hwcMode = statsScratch[5].toInt(),
                    socketConnected = statsScratch[6] != 0L,
                    viewLeft = statsScratch[7].toFloat(),
                    viewTop = statsScratch[8].toFloat(),
                    viewWidth = statsScratch[9].toFloat().coerceAtLeast(1f),
                    viewHeight = statsScratch[10].toFloat().coerceAtLeast(1f),
                    cursorVisible = statsScratch[11] != 0L
                )
            }
        }
    }

    fun isSocketConnected(): Boolean = readStats().socketConnected

    companion object {
        const val CTRL_MAGIC = 0x454E5432

        // Process-wide single clipboard IO thread: the bridge is recreated per
        // DesktopActivity recreation, and an instance-level executor leaked one idle
        // daemon thread each time.
        private val clipIoExecutor by lazy {
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "entropic-clip-io").apply { isDaemon = true }
            }
        }

        fun describeDisplayStack(context: Context, rootfsDir: File?, distroId: String? = null): DisplayStackReport {
            val details = mutableListOf<String>()
            val hasPresentdSrc = runCatching {
                context.assets.open("scripts/entropic-presentd.c").use { true }
            }.getOrDefault(false)
            val hasShmShimSrc = runCatching {
                context.assets.open("scripts/entropic-shm-shim.c").use { true }
            }.getOrDefault(false)
            val hasWlPresentdSrc = runCatching {
                context.assets.open("scripts/entropic-wl-presentd.c").use { true }
            }.getOrDefault(false)
            val hwcSo = File(context.applicationInfo.nativeLibraryDir, "libentropic_hwc.so")
            val hasHwcSo = hwcSo.isFile
            val nativeHz = HardwareProbe(context).queryNativeRefreshHz()

            details += "Host HWC engine: ASurfaceControl + AHardwareBuffer + NEON/Vulkan (lib=${if (hasHwcSo) "${hwcSo.length() / 1024}KB" else "MISSING"}, panel=${nativeHz}Hz)"
            details += "Wayland compositor: entropic-wl-presentd.c=${if (hasWlPresentdSrc) "OK" else "MISSING"} -> unified libentropic_hwc.so (DPU cursor_sc)"
            details += "Guest sources: presentd-v2=$hasPresentdSrc | wl-presentd=$hasWlPresentdSrc | MIT-SHM shim=$hasShmShimSrc"

            val hydrantRt = distroId?.takeIf { it.isNotBlank() }?.let {
                EntropicContracts.nodeRuntimeDir(context, it)
            }
            val hydrantWlSock = hydrantRt?.let { File(it, "wayland-0") }
            if (hydrantWlSock != null && hydrantWlSock.exists()) {
                details += "Live session: Native Wayland compositor active (${hydrantWlSock.name})"
            }
            val hydrantHdr = hydrantRt?.let { File(it, XlorieBridge.STATE_HDR_FILE_NAME) }
            val hdrFile = if (hydrantHdr != null && hydrantHdr.isFile) {
                hydrantHdr
            } else {
                File(EntropicContracts.entropicRuntimeDir(context), XlorieBridge.STATE_HDR_FILE_NAME)
            }
            if (hdrFile.isFile && hdrFile.length() >= 128L) {
                runCatching {
                    RandomAccessFile(hdrFile, "r").use { raf ->
                        val hdr = ByteArray(128)
                        raf.readFully(hdr)
                        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                        if (bb.getInt(0) == CTRL_MAGIC) {
                            val w = bb.getInt(8)
                            val h = bb.getInt(12)
                            val hz = bb.getInt(32)
                            val mode = bb.getInt(36)
                            val seq = bb.getLong(40)
                            val modeName = if (mode == EntropicHwcNative.MODE_DMABUF_GPU) "DMA-BUF GPU" else "Zero-Disk SCM_RIGHTS"
                            details += "Live session: ${w}x${h} @ ${hz}Hz ($modeName, seq=$seq)"
                        }
                    }
                }
            }

            if (rootfsDir == null) {
                return DisplayStackReport(
                    ready = hasHwcSo && hasPresentdSrc && hasShmShimSrc,
                    summary = "Direct HWC${if (hasWlPresentdSrc) " + Wayland" else ""} display engine ready (${nativeHz}Hz ASurfaceControl)",
                    details = details
                )
            }

            val hasXvfb = File(rootfsDir, "usr/bin/Xvfb").exists()
            val hasPresentd = File(rootfsDir, "usr/local/bin/entropic-presentd").exists()
            val hasWlPresentd = File(rootfsDir, "usr/local/bin/entropic-wl-presentd").exists()
            val hasShmSo = File(rootfsDir, "usr/local/lib/libentropic_shm.so").exists()
            details += "Guest binaries: Xvfb=${if (hasXvfb) "OK" else "auto-install"} | presentd-v2=${if (hasPresentd) "compiled" else "auto-compile"} | wl-presentd=${if (hasWlPresentd) "compiled" else "auto-compile"} | libentropic_shm=${if (hasShmSo) "compiled" else "auto-compile"}"

            val ready = hasHwcSo && hasPresentdSrc && hasShmShimSrc
            val summary = when {
                !ready -> "Native HWC display library missing from package"
                hasXvfb && hasPresentd && hasShmSo ->
                    "Direct HWC${if (hasWlPresentdSrc) " + Wayland" else ""} display stack ready (MIT-SHM + SCM_RIGHTS + ${nativeHz}Hz ASurfaceControl)"
                else ->
                    "Direct HWC${if (hasWlPresentdSrc) " + Wayland" else ""} host ready (${nativeHz}Hz ASurfaceControl; guest binaries provision on first boot)"
            }
            return DisplayStackReport(ready = ready, summary = summary, details = details)
        }
    }
}
