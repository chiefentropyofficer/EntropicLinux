package com.entropic.linux.runtime

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.entropic.linux.EntropicContracts
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class RingFrameSnapshot(
    val width: Int,
    val height: Int,
    val stride: Int,
    val format: Int,
    val slotCount: Int,
    val slotBytes: Int,
    val activeSlot: Int,
    val targetFps: Int,
    val frameSeq: Long,
    val dirtyX: Int,
    val dirtyY: Int,
    val dirtyW: Int,
    val dirtyH: Int,
    val cursorSeq: Int,
    val cursorW: Int,
    val cursorH: Int,
    val cursorXHot: Int,
    val cursorYHot: Int,
    val cursorX: Int,
    val cursorY: Int,
    val cursorVisible: Boolean
)

data class DisplayStackReport(
    val ready: Boolean,
    val summary: String,
    val details: List<String>
)

class EntropicDisplayBridge(private val context: Context) {

    private val running = AtomicBoolean(false)
    private val outQueue = LinkedBlockingQueue<ByteArray>(256)

    @Volatile private var ringRaf: RandomAccessFile? = null
    @Volatile private var ringChannel: FileChannel? = null
    @Volatile private var ringMap: MappedByteBuffer? = null
    @Volatile private var mappedLen: Long = 0L
    @Volatile private var mappedLastMod: Long = 0L
    @Volatile private var socketConnected: Boolean = false
    @Volatile private var ioThread: Thread? = null

    val ringFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), XlorieBridge.RING_FILE_NAME)

    val socketFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), XlorieBridge.SOCKET_FILE_NAME)

    fun isSocketConnected(): Boolean = socketConnected

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ioThread = Thread({ socketLoop() }, "entropic-display-io").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        outQueue.clear()
        ioThread?.interrupt()
        ioThread = null
        closeRing()
    }

    @Synchronized
    fun ensureRingMapped(): MappedByteBuffer? {
        val f = ringFile
        if (!f.isFile) {
            closeRing()
            return null
        }
        val len = f.length()
        if (len < SLOTS_OFFSET + 4096L) return null
        val mod = f.lastModified()
        val cur = ringMap
        if (cur != null && mappedLen == len) {
            val magic = cur.getInt(OFF_MAGIC)
            if (magic == RING_MAGIC) return cur
        }
        closeRing()
        return runCatching {
            val raf = RandomAccessFile(f, "r")
            val ch = raf.channel
            val map = ch.map(FileChannel.MapMode.READ_ONLY, 0L, len)
            map.order(ByteOrder.LITTLE_ENDIAN)
            if (map.getInt(OFF_MAGIC) != RING_MAGIC) {
                runCatching { ch.close() }
                runCatching { raf.close() }
                null
            } else {
                ringRaf = raf
                ringChannel = ch
                ringMap = map
                mappedLen = len
                mappedLastMod = mod
                map
            }
        }.getOrNull()
    }

    @Synchronized
    private fun closeRing() {
        ringMap = null
        mappedLen = 0L
        mappedLastMod = 0L
        runCatching { ringChannel?.close() }
        runCatching { ringRaf?.close() }
        ringChannel = null
        ringRaf = null
    }

    fun readSnapshot(): RingFrameSnapshot? {
        val map = ensureRingMapped() ?: return null
        if (map.getInt(OFF_MAGIC) != RING_MAGIC) return null
        val seq = map.getLong(OFF_FRAME_SEQ)
        val width = map.getInt(OFF_WIDTH)
        val height = map.getInt(OFF_HEIGHT)
        val stride = map.getInt(OFF_STRIDE)
        val format = map.getInt(OFF_FORMAT)
        val slotCount = map.getInt(OFF_SLOT_COUNT)
        val slotBytes = map.getInt(OFF_SLOT_BYTES)
        val activeSlot = map.getInt(OFF_ACTIVE_SLOT)
        val targetFps = map.getInt(OFF_TARGET_FPS)
        val dirtyX = map.getInt(OFF_DIRTY_X)
        val dirtyY = map.getInt(OFF_DIRTY_Y)
        val dirtyW = map.getInt(OFF_DIRTY_W)
        val dirtyH = map.getInt(OFF_DIRTY_H)
        val cursorSeq = map.getInt(OFF_CURSOR_SEQ)
        val cursorW = map.getInt(OFF_CURSOR_W)
        val cursorH = map.getInt(OFF_CURSOR_H)
        val cursorXHot = map.getInt(OFF_CURSOR_XHOT)
        val cursorYHot = map.getInt(OFF_CURSOR_YHOT)
        val cursorX = map.getInt(OFF_CURSOR_X)
        val cursorY = map.getInt(OFF_CURSOR_Y)
        val cursorVisible = map.getInt(OFF_CURSOR_VISIBLE) != 0
        if (width <= 0 || height <= 0 || slotCount <= 0 || slotBytes <= 0) return null
        val safeSlot = activeSlot.coerceIn(0, slotCount - 1)
        return RingFrameSnapshot(
            width = width, height = height, stride = stride, format = format,
            slotCount = slotCount, slotBytes = slotBytes, activeSlot = safeSlot,
            targetFps = targetFps, frameSeq = seq,
            dirtyX = dirtyX, dirtyY = dirtyY, dirtyW = dirtyW, dirtyH = dirtyH,
            cursorSeq = cursorSeq, cursorW = cursorW, cursorH = cursorH,
            cursorXHot = cursorXHot, cursorYHot = cursorYHot,
            cursorX = cursorX, cursorY = cursorY, cursorVisible = cursorVisible
        )
    }

    fun duplicateSlotView(slotIndex: Int, slotBytes: Int): ByteBuffer? {
        val map = ringMap ?: return null
        val start = SLOTS_OFFSET + slotIndex * slotBytes
        val end = start + slotBytes
        if (start < SLOTS_OFFSET || end > map.capacity()) return null
        return map.duplicate().apply {
            order(ByteOrder.LITTLE_ENDIAN)
            position(start)
            limit(end)
        }
    }

    fun duplicateCursorView(cursorW: Int, cursorH: Int): ByteBuffer? {
        val map = ringMap ?: return null
        if (cursorW <= 0 || cursorH <= 0 || cursorW > CURSOR_MAX_DIM || cursorH > CURSOR_MAX_DIM) return null
        val bytes = cursorW * cursorH * 4
        val end = CURSOR_OFFSET + bytes
        if (end > SLOTS_OFFSET || end > map.capacity()) return null
        return map.duplicate().apply {
            order(ByteOrder.LITTLE_ENDIAN)
            position(CURSOR_OFFSET)
            limit(end)
        }
    }

    fun sendMouseMove(x: Int, y: Int) = enqueueInput(IN_MOUSE_MOVE, x, y, 0, 0, 0)
    fun sendMouseButton(button: Int, down: Boolean) = enqueueInput(IN_MOUSE_BUTTON, button, if (down) 1 else 0, 0, 0, 0)
    fun sendKeyEvent(x11Keycode: Int, down: Boolean) = enqueueInput(IN_KEY_EVENT, x11Keycode, if (down) 1 else 0, 0, 0, 0)
    fun requestFullRefresh() = enqueueInput(IN_FULL_REFRESH, 0, 0, 0, 0, 0)
    fun setGuestCursorHidden(hidden: Boolean) = enqueueInput(IN_HIDE_CURSOR, if (hidden) 1 else 0, 0, 0, 0, 0)

    private fun enqueueInput(type: Int, a: Int, b: Int, c: Int, d: Int, e: Int) {
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(type).putInt(a).putInt(b).putInt(c).putInt(d).putInt(e)
        if (!outQueue.offer(buf.array())) {
            outQueue.poll()
            outQueue.offer(buf.array())
        }
    }

    private fun socketLoop() {
        while (running.get()) {
            val sockPath = socketFile
            if (!sockPath.exists()) {
                socketConnected = false
                runCatching { Thread.sleep(250L) }
                continue
            }
            var ls: LocalSocket? = null
            try {
                ls = LocalSocket()
                ls.connect(LocalSocketAddress(sockPath.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                ls.soTimeout = 100
                socketConnected = true
                val out = ls.outputStream
                // Hide guest cursor so Android renders it natively at 60 Hz, and force a clean full frame
                setGuestCursorHidden(true)
                requestFullRefresh()
                while (running.get()) {
                    val pkt = outQueue.poll(100L, TimeUnit.MILLISECONDS)
                    if (pkt != null) {
                        out.write(pkt)
                        out.flush()
                    }
                    if (!sockPath.exists()) break
                }
            } catch (_: Throwable) {
                socketConnected = false
                runCatching { Thread.sleep(300L) }
            } finally {
                socketConnected = false
                runCatching { ls?.close() }
            }
        }
    }

    companion object {
        const val RING_MAGIC = 0x454E5452
        const val CURSOR_MAX_DIM = 64
        const val CURSOR_OFFSET = 128
        const val SLOTS_OFFSET = 20480
        const val FMT_BGRX8888 = 1
        const val FMT_RGBX8888 = 2

        private const val OFF_MAGIC = 0
        private const val OFF_WIDTH = 8
        private const val OFF_HEIGHT = 12
        private const val OFF_STRIDE = 16
        private const val OFF_FORMAT = 20
        private const val OFF_SLOT_COUNT = 24
        private const val OFF_SLOT_BYTES = 28
        private const val OFF_ACTIVE_SLOT = 32
        private const val OFF_TARGET_FPS = 36
        private const val OFF_FRAME_SEQ = 40
        private const val OFF_DIRTY_X = 48
        private const val OFF_DIRTY_Y = 52
        private const val OFF_DIRTY_W = 56
        private const val OFF_DIRTY_H = 60
        private const val OFF_CURSOR_SEQ = 64
        private const val OFF_CURSOR_W = 68
        private const val OFF_CURSOR_H = 72
        private const val OFF_CURSOR_XHOT = 76
        private const val OFF_CURSOR_YHOT = 80
        private const val OFF_CURSOR_X = 84
        private const val OFF_CURSOR_Y = 88
        private const val OFF_CURSOR_VISIBLE = 92

        private const val IN_MOUSE_MOVE = 1
        private const val IN_MOUSE_BUTTON = 2
        private const val IN_KEY_EVENT = 3
        private const val IN_FULL_REFRESH = 4
        private const val IN_HIDE_CURSOR = 5

        fun describeDisplayStack(context: Context, rootfsDir: File?): DisplayStackReport {
            val details = mutableListOf<String>()
            val hasAssetC = runCatching {
                context.assets.open("scripts/entropic-presentd.c").use { true }
            }.getOrDefault(false)
            val hasGlPresenter = runCatching {
                Class.forName("com.entropic.linux.runtime.EntropicGlRenderer", false, context.classLoader)
            }.isSuccess
            details += "Host presenter: GLES3 30->60 2x Frame Sampling (present=$hasGlPresenter, daemonSrc=$hasAssetC)"

            val ring = File(EntropicContracts.entropicRuntimeDir(context), XlorieBridge.RING_FILE_NAME)
            if (ring.isFile && ring.length() >= SLOTS_OFFSET) {
                runCatching {
                    RandomAccessFile(ring, "r").use { raf ->
                        val hdr = ByteArray(128)
                        raf.readFully(hdr)
                        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                        if (bb.getInt(OFF_MAGIC) == RING_MAGIC) {
                            val w = bb.getInt(OFF_WIDTH)
                            val h = bb.getInt(OFF_HEIGHT)
                            val fps = bb.getInt(OFF_TARGET_FPS)
                            val seq = bb.getLong(OFF_FRAME_SEQ)
                            details += "Live ring: ${w}x${h} @ ${fps}Hz producer -> 60Hz host (seq=$seq)"
                        }
                    }
                }
            }

            if (rootfsDir == null) {
                return DisplayStackReport(
                    ready = hasAssetC && hasGlPresenter,
                    summary = "Baremetal GLES3 display host ready (Xvfb + entropic-presentd install with Linux)",
                    details = details
                )
            }
            val hasXvfb = File(rootfsDir, "usr/bin/Xvfb").exists()
            val hasPresentd = File(rootfsDir, "usr/local/bin/entropic-presentd").exists()
            details += "Guest Xvfb=${if (hasXvfb) "OK" else "auto-install on first boot"} | entropic-presentd=${if (hasPresentd) "compiled" else "auto-compile on first boot"}"
            val ready = hasAssetC && hasGlPresenter
            val summary = if (hasXvfb && hasPresentd) {
                "Baremetal display bridge ready (Xvfb + entropic-presentd + GLES3 30->60)"
            } else if (hasXvfb) {
                "Baremetal display bridge ready (Xvfb installed; entropic-presentd compiles on first desktop boot)"
            } else {
                "Baremetal GLES3 host ready (Xvfb + entropic-presentd auto-provision on first desktop boot)"
            }
            return DisplayStackReport(ready = ready, summary = summary, details = details)
        }
    }
}
