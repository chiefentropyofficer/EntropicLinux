package com.entropic.linux.runtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.system.Os
import android.util.Range
import androidx.core.content.ContextCompat
import com.entropic.linux.EntropicContracts
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * On-demand rootless Camera2 -> YUYV shared-memory ring producer.
 * Opens Android camera hardware ONLY while a Linux client holds /dev/video0 active.
 */
class CameraBridgeServer(private val context: Context) {

    private val running = AtomicBoolean(false)
    private val activeClients = AtomicInteger(0)
    private val generation = AtomicLong(0L)
    private val activeClientSockets: MutableSet<LocalSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<LocalSocket, Boolean>())

    @Volatile private var preferredLens: String = "front"
    @Volatile private var reqWidth: Int = 640
    @Volatile private var reqHeight: Int = 480
    @Volatile private var curWidth: Int = 640
    @Volatile private var curHeight: Int = 480
    @Volatile private var slotBytes: Int = align4K(640 * 480 * 2)
    @Volatile private var nextSlot: Int = 0
    @Volatile private var frameSeq: Long = 0L
    @Volatile private var logger: ((String) -> Unit)? = null

    private var bindSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    private var acceptThread: Thread? = null

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    /** Monotonic id of the latest issued openCamera request; stale async onOpened callbacks close themselves. */
    private var openReqSeq = 0
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var scratchFrame: ByteArray = ByteArray(640 * 480 * 2)

    private var ringRaf: RandomAccessFile? = null
    private var ringChannel: FileChannel? = null

    // Published from the accept thread under camLock but consumed by the camHandler callback
    // thread in publishYuvImageAsYuyv — must be @Volatile so the callback never races a stale mapping.
    @Volatile private var ringMap: MappedByteBuffer? = null

    private val camLock = Any()

    @Volatile private var activeRuntimeDir: File? = null

    val ringFile: File
        get() = File(activeRuntimeDir ?: EntropicContracts.entropicRuntimeDir(context), RING_NAME)

    val socketFile: File
        get() = File(activeRuntimeDir ?: EntropicContracts.entropicRuntimeDir(context), SOCK_NAME)

    val cfgFile: File
        get() = File(activeRuntimeDir ?: EntropicContracts.entropicRuntimeDir(context), CFG_NAME)

    fun start(
        onLog: (String) -> Unit,
        targetRuntimeDir: File = EntropicContracts.entropicRuntimeDir(context)
    ) {
        logger = onLog
        if (running.get()) stop()
        activeRuntimeDir = targetRuntimeDir.apply { mkdirs() }
        if (!running.compareAndSet(false, true)) return
        val myGen = generation.incrementAndGet()
        preferredLens = readLensConfig()
        ensureRingMapped(640, 480)
        writeStatus(STATUS_IDLE)

        val thread = HandlerThread("entropic-camera2").apply { start() }
        camThread = thread
        camHandler = Handler(thread.looper)

        acceptThread = Thread({ acceptLoop(myGen) }, "entropic-cam-sock").apply {
            isDaemon = true
            start()
        }
        onLog("[CAM] V4L2 bridge listening on /tmp/entropic/$SOCK_NAME (lens=$preferredLens)")
    }

    fun stop() {
        generation.incrementAndGet()
        running.set(false)
        activeClients.set(0)
        activeClientSockets.forEach { sock -> runCatching { sock.close() } }
        activeClientSockets.clear()
        closeCameraHardware()
        /* R9-15: same adopted-fd alias as HostRadioBridge — close exactly one owner. */
        runCatching { serverSocket?.close() }
        serverSocket = null
        bindSocket = null
        val prev = acceptThread
        acceptThread = null
        prev?.interrupt()
        if (prev != null && prev != Thread.currentThread()) {
            runCatching { prev.join(350L) }
        }
        runCatching { socketFile.delete() }
        runCatching { camThread?.quitSafely() }
        camThread = null
        camHandler = null
        closeRing()
    }

    fun setPreferredLens(lens: String, onLog: (String) -> Unit) {
        logger = onLog
        val clean = when (lens.lowercase()) {
            "back", "rear" -> "back"
            "off" -> "off"
            else -> "front"
        }
        preferredLens = clean
        runCatching { cfgFile.writeText("$clean\n") }
        onLog("[CAM] Preferred webcam lens set to $clean")
        synchronized(camLock) {
            if (clean == "off") {
                closeCameraHardwareLocked()
                writeStatus(STATUS_IDLE)
            } else if (activeClients.get() > 0) {
                closeCameraHardwareLocked()
                openCameraHardwareLocked(reqWidth, reqHeight)
            }
        }
    }

    private fun readLensConfig(): String {
        val v = runCatching { cfgFile.readText().trim().lowercase() }.getOrDefault("front")
        return when (v) {
            "back", "rear" -> "back"
            "off" -> "off"
            else -> "front"
        }
    }

    private fun acceptLoop(myGen: Long) {
        try {
            val sockFile = socketFile
            sockFile.parentFile?.mkdirs()
            sockFile.delete()
            val ls = LocalSocket(LocalSocket.SOCKET_STREAM)
            ls.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            runCatching { Os.chmod(sockFile.absolutePath, 0x1B6) }
            Os.listen(ls.fileDescriptor, 16)
            bindSocket = ls
            val srv = LocalServerSocket(ls.fileDescriptor)
            serverSocket = srv

            while (running.get() && generation.get() == myGen) {
                val client = srv.accept() ?: break
                if (!running.get() || generation.get() != myGen) {
                    runCatching { client.close() }
                    break
                }
                activeClientSockets.add(client)
                Thread({ handleClient(client, myGen) }, "entropic-cam-client").apply {
                    isDaemon = true
                    start()
                }
            }
        } catch (t: Throwable) {
            if (running.get() && generation.get() == myGen) {
                logger?.invoke("[CAM:WARN] Control socket ended: ${t.message}")
            }
        }
    }

    private fun handleClient(client: LocalSocket, myGen: Long) {
        var counted = false
        try {
            val din = DataInputStream(client.inputStream)
            val raw = ByteArray(16)
            while (running.get() && generation.get() == myGen) {
                din.readFully(raw)
                if (generation.get() != myGen) break
                val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val cmd = bb.getInt(0)
                val w = bb.getInt(4).coerceIn(320, 1280)
                val h = bb.getInt(8).coerceIn(240, 720)
                when (cmd) {
                    CMD_START -> {
                        preferredLens = readLensConfig()
                        reqWidth = w
                        reqHeight = h
                        if (!counted) {
                            counted = true
                            activeClients.incrementAndGet()
                        }
                        synchronized(camLock) {
                            if (generation.get() == myGen) {
                                openCameraHardwareLocked(w, h)
                            }
                        }
                    }
                    CMD_STOP -> {
                        if (counted) {
                            counted = false
                            if (generation.get() == myGen && activeClients.decrementAndGet() <= 0) {
                                activeClients.set(0)
                                closeCameraHardware()
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Client disconnected
        } finally {
            activeClientSockets.remove(client)
            runCatching { client.close() }
            if (counted && generation.get() == myGen && activeClients.decrementAndGet() <= 0) {
                activeClients.set(0)
                closeCameraHardware()
            }
        }
    }

    private fun openCameraHardwareLocked(targetW: Int, targetH: Int) {
        if (preferredLens == "off") {
            writeStatus(STATUS_IDLE)
            return
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            writeStatus(STATUS_NO_PERM)
            logger?.invoke("[CAM:WARN] CAMERA permission not granted. Open Desktop toolbar -> tap 'Cam: Front' to grant.")
            return
        }

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val wantFacing = if (preferredLens == "back") CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
        // R7-28: the whole characteristics/sizes lookup is guarded — a camera-service hiccup
        // here (CameraAccessException/IllegalArgumentException while the service restarts)
        // used to propagate into handleClient's `catch (Throwable)`, which treats ANY
        // throwable as client death and drops the connection while the shim still believes
        // it is streaming (frozen EAGAIN feed until a full device reopen). Now: log, report
        // ERROR into the ring, keep the client connection — the next CMD_START retries.
        val probe = runCatching {
            val id = cm.cameraIdList.firstOrNull { cid ->
                runCatching { cm.getCameraCharacteristics(cid).get(CameraCharacteristics.LENS_FACING) == wantFacing }.getOrDefault(false)
            } ?: cm.cameraIdList.firstOrNull() ?: return@runCatching null
            val chars = cm.getCameraCharacteristics(id)
            val scalerMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            Triple(id, scalerMap?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty(), chars)
        }.onFailure {
            writeStatus(STATUS_ERROR)
            logger?.invoke("[CAM:ERR] Camera characteristics lookup failed (service hiccup?): ${it.message}; keeping client connection")
        }.getOrNull() ?: return
        val camId = probe.first
        val sizes = probe.second
        val chars = probe.third
        val chosen = sizes.minByOrNull { s ->
            kotlin.math.abs(s.width - targetW) + kotlin.math.abs(s.height - targetH)
        }
        val w = chosen?.width ?: targetW
        val h = chosen?.height ?: targetH
        // R7-24: guard the reopen against the geometry we actually REQUEST from the camera
        // (the nearest supported YUV_420_888 size), not the guest's requested target. When
        // the sensor has no exact 640x480 YUV mode (e.g. it delivers 640x360), the old guard
        // (curWidth == targetW) never matched, so every CMD_START did a full close+reopen —
        // a visible ~0.5 s camera flap on each stream restart. With the honest comparison,
        // repeated starts at the same effective geometry are no-ops.
        if (cameraDevice != null && curWidth == w && curHeight == h) return
        closeCameraHardwareLocked()

        ensureRingMapped(w, h)

        val handler = camHandler ?: return
        val reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                publishYuvImageAsYuyv(img)
            } finally {
                img.close()
            }
        }, handler)
        imageReader = reader

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val bestFps = fpsRanges.firstOrNull { it.upper == 30 && it.lower <= 30 }
            ?: fpsRanges.minByOrNull { kotlin.math.abs(it.upper - 30) }

        val myOpenSeq = ++openReqSeq
        try {
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(camLock) {
                        if (!running.get() || activeClients.get() <= 0) {
                            camera.close()
                            return
                        }
                        // A re-open can race the async open: setPreferredLens/second START
                        // may have issued close+open again before this callback fires. A
                        // stale open's device must never be installed — overwriting the
                        // live one leaked a CameraDevice (and on single-open HALs killed
                        // the camera until process restart).
                        if (myOpenSeq != openReqSeq || cameraDevice != null) {
                            logger?.invoke("[CAM:WARN] Stale async open delivered after re-open; closing stale device.")
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        startCaptureSessionLocked(camera, reader, handler, bestFps)
                    }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    synchronized(camLock) {
                        // A STALE open's error/disconnect must not tear down the newer
                        // request: its closeCameraHardware() bumped openReqSeq and made the
                        // newest open's onOpened fail its sequence check — leaving the
                        // camera dead for the whole session. Only teardown for the CURRENT
                        // open; stale callbacks just log.
                        if (myOpenSeq != openReqSeq) {
                            logger?.invoke("[CAM:WARN] Stale async open disconnected; ignoring.")
                            return
                        }
                    }
                    closeCameraHardware()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    synchronized(camLock) {
                        if (myOpenSeq != openReqSeq) {
                            logger?.invoke("[CAM:WARN] Stale async open errored ($error); ignoring.")
                            return
                        }
                    }
                    writeStatus(STATUS_ERROR)
                    logger?.invoke("[CAM:ERR] Camera2 device error=$error")
                    closeCameraHardware()
                }
            }, handler)
        } catch (se: SecurityException) {
            writeStatus(STATUS_NO_PERM)
            logger?.invoke("[CAM:WARN] Camera2 SecurityException: ${se.message}")
            closeCameraHardwareLocked()
        } catch (t: Throwable) {
            writeStatus(STATUS_ERROR)
            logger?.invoke("[CAM:ERR] Camera2 open failed: ${t.message}")
            closeCameraHardwareLocked()
        }
    }

    private fun startCaptureSessionLocked(
        camera: CameraDevice,
        reader: ImageReader,
        handler: Handler,
        fpsRange: Range<Int>?
    ) {
        val surface = reader.surface
        val executor = Executor { cmd -> handler.post(cmd) }
        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(surface)),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    synchronized(camLock) {
                        if (cameraDevice !== camera) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        runCatching {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                if (fpsRange != null) {
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                                }
                            }
                            session.setRepeatingRequest(req.build(), null, handler)
                            writeStatus(STATUS_STREAMING)
                            logger?.invoke("[CAM] Streaming $preferredLens camera ${curWidth}x${curHeight} YUYV -> /dev/video0")
                        }.onFailure {
                            writeStatus(STATUS_ERROR)
                            logger?.invoke("[CAM:ERR] Repeating request failed: ${it.message}")
                        }
                    }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    writeStatus(STATUS_ERROR)
                    logger?.invoke("[CAM:ERR] CaptureSession configure failed")
                }
            }
        )
        runCatching { camera.createCaptureSession(cfg) }.onFailure {
            writeStatus(STATUS_ERROR)
            logger?.invoke("[CAM:ERR] createCaptureSession failed: ${it.message}")
        }
    }

    fun releaseForPause() {
        synchronized(camLock) {
            if (cameraDevice != null || captureSession != null || imageReader != null) {
                closeCameraHardwareLocked()
                logger?.invoke("[CAM] Released camera hardware while session is paused.")
            }
        }
    }

    fun resumeFromPause() {
        synchronized(camLock) {
            if (running.get() && activeClients.get() > 0 && preferredLens != "off" && cameraDevice == null) {
                openCameraHardwareLocked(reqWidth, reqHeight)
            }
        }
    }

    private fun closeCameraHardware() {
        synchronized(camLock) {
            closeCameraHardwareLocked()
        }
    }

    private fun closeCameraHardwareLocked() {
        // Invalidate any in-flight async open: its onOpened must self-close instead of
        // installing a device we just tore down.
        openReqSeq++
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        writeStatus(STATUS_IDLE)
    }

    @Synchronized
    private fun ensureRingMapped(w: Int, h: Int) {
        val neededSlot = align4K(w * h * 2)
        val totalLen = DATA_OFFSET.toLong() + neededSlot.toLong() * RING_SLOTS
        if (ringMap != null && curWidth == w && curHeight == h && slotBytes == neededSlot) return
        closeRing()
        curWidth = w
        curHeight = h
        slotBytes = neededSlot
        if (scratchFrame.size < w * h * 2) scratchFrame = ByteArray(w * h * 2)
        runCatching {
            val f = ringFile
            f.parentFile?.mkdirs()
            val raf = RandomAccessFile(f, "rw")
            raf.setLength(totalLen)
            runCatching { Os.chmod(f.absolutePath, 0x1B6) }
            val ch = raf.channel
            val map = ch.map(FileChannel.MapMode.READ_WRITE, 0L, totalLen)
            map.order(ByteOrder.LITTLE_ENDIAN)
            map.putInt(OFF_MAGIC, RING_MAGIC)
            map.putInt(OFF_VERSION, 1)
            map.putInt(OFF_WIDTH, w)
            map.putInt(OFF_HEIGHT, h)
            map.putInt(OFF_STRIDE, w * 2)
            map.putInt(OFF_FORMAT, FMT_YUYV)
            map.putInt(OFF_SLOT_COUNT, RING_SLOTS)
            map.putInt(OFF_SLOT_BYTES, neededSlot)
            map.putInt(OFF_ACTIVE_SLOT, 0)
            map.putInt(OFF_LENS, lensCode(preferredLens))
            map.putLong(OFF_FRAME_SEQ, frameSeq)
            map.putLong(OFF_TIMESTAMP_NS, SystemClock.elapsedRealtimeNanos())
            map.putInt(OFF_STATUS, STATUS_IDLE)
            ringRaf = raf
            ringChannel = ch
            ringMap = map
        }
    }

    @Synchronized
    private fun closeRing() {
        ringMap = null
        runCatching { ringChannel?.close() }
        runCatching { ringRaf?.close() }
        ringChannel = null
        ringRaf = null
    }

    private fun writeStatus(status: Int) {
        val map = ringMap ?: return
        map.putInt(OFF_LENS, lensCode(preferredLens))
        map.putInt(OFF_STATUS, status)
    }

    private fun publishYuvImageAsYuyv(image: Image) {
        // R7-25: snapshot the ring geometry (AND the mapping itself) under camLock, together.
        // An in-flight ImageReader callback during a 1280x720 -> 640x480 remap could otherwise
        // read the old curWidth with the new slotBytes (a torn pair): slotOffset + w*h*2 then
        // exceeded the mapping's capacity and the resulting BufferOverflowException killed
        // the :session process — which hosts every running distro. All locals below are
        // mutually consistent (old map + old geometry), so the put is always in-bounds.
        val map: MappedByteBuffer
        val ringW: Int
        val ringH: Int
        val ringSlotBytes: Int
        synchronized(camLock) {
            val m = ringMap ?: return
            map = m
            ringW = curWidth
            ringH = curHeight
            ringSlotBytes = slotBytes
        }
        val w = image.width
        val h = image.height
        if (w != ringW || h != ringH) return
        val planes = image.planes
        if (planes.size < 3) return

        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        val yRowStride = planes[0].rowStride
        val uRowStride = planes[1].rowStride
        val uPixStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixStride = planes[2].pixelStride
        val yCap = yBuf.limit()
        val uCap = uBuf.limit()
        val vCap = vBuf.limit()

        val out = scratchFrame
        var dst = 0
        val flipH = (preferredLens == "front")
        for (row in 0 until h) {
            val yRowOff = row * yRowStride
            val uvRow = row shr 1
            val uRowOff = uvRow * uRowStride
            val vRowOff = uvRow * vRowStride
            var x = 0
            while (x < w - 1) {
                val sx0 = if (flipH) (w - 1 - x) else x
                val sx1 = if (flipH) (w - 2 - x) else (x + 1)
                val uvCol = (if (flipH) sx1 else sx0) shr 1
                val yi0 = yRowOff + sx0
                val yi1 = yRowOff + sx1
                val ui = uRowOff + uvCol * uPixStride
                val vi = vRowOff + uvCol * vPixStride
                out[dst] = if (yi0 < yCap) yBuf.get(yi0) else 0
                out[dst + 1] = if (ui < uCap) uBuf.get(ui) else (-128).toByte()
                out[dst + 2] = if (yi1 < yCap) yBuf.get(yi1) else 0
                out[dst + 3] = if (vi < vCap) vBuf.get(vi) else (-128).toByte()
                dst += 4
                x += 2
            }
        }

        val s = nextSlot
        val slotOffset = DATA_OFFSET + s * ringSlotBytes
        val dup = map.duplicate()
        dup.position(slotOffset)
        dup.put(out, 0, w * h * 2)

        val seq = frameSeq + 1L
        frameSeq = seq
        nextSlot = (s + 1) % RING_SLOTS
        map.putInt(OFF_ACTIVE_SLOT, s)
        map.putInt(OFF_LENS, lensCode(preferredLens))
        map.putLong(OFF_TIMESTAMP_NS, SystemClock.elapsedRealtimeNanos())
        map.putInt(OFF_STATUS, STATUS_STREAMING)
        map.putLong(OFF_FRAME_SEQ, seq)
    }

    private fun lensCode(lens: String): Int = when (lens) {
        "front" -> 1
        "back" -> 2
        else -> 0
    }

    companion object {
        const val RING_NAME = "cam.ring"
        const val SOCK_NAME = "cam.sock"
        const val CFG_NAME = "cam.cfg"
        const val RING_MAGIC = 0x4543414D
        const val RING_SLOTS = 3
        const val DATA_OFFSET = 4096
        const val FMT_YUYV = 1

        private const val OFF_MAGIC = 0
        private const val OFF_VERSION = 4
        private const val OFF_WIDTH = 8
        private const val OFF_HEIGHT = 12
        private const val OFF_STRIDE = 16
        private const val OFF_FORMAT = 20
        private const val OFF_SLOT_COUNT = 24
        private const val OFF_SLOT_BYTES = 28
        private const val OFF_ACTIVE_SLOT = 32
        private const val OFF_LENS = 36
        private const val OFF_FRAME_SEQ = 40
        private const val OFF_TIMESTAMP_NS = 48
        private const val OFF_STATUS = 56

        private const val STATUS_IDLE = 0
        private const val STATUS_STREAMING = 1
        private const val STATUS_NO_PERM = 2
        private const val STATUS_ERROR = 3

        private const val CMD_START = 1
        private const val CMD_STOP = 2

        private fun align4K(n: Int): Int = (n + 4095) and 4095.inv()
    }
}
