@file:Suppress("DEPRECATION")
package com.entropic.linux.runtime

import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.view.Surface
import com.entropic.linux.EntropicContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Universal Android Hardware Codec Engine (MediaCodecVaServer).
 *
 * Exposes EVERY video & audio hardware/software codec reported by Android's MediaCodecList
 * (H.264/AVC, H.265/HEVC, VP9, AV1, VP8, MPEG-4, MPEG-2, H.263, Dolby Vision, AAC, Opus,
 * FLAC, MP3, Vorbis, AMR-NB, AMR-WB, AC-3, E-AC-3, plus arbitrary MIME passthrough) to
 * every Linux distro over a single UNIX control socket (/tmp/entropic/termux-va.sock):
 *
 *  - Protocol v3 (0x444D4400): 100% wire-compatible with termuxva_drv_video.so, upgraded with
 *    hardware-first codec selection, reusable buffers (zero per-frame GC), crop-aware Image
 *    extraction, SPS/PPS CSD auto-tagging, INFO_OUTPUT_FORMAT_CHANGED drain, and EOS flush.
 *  - Protocol v4 ("EVA4" / 0x45564134): zero-copy /tmp/entropic/va-shm-<id>.ring shared-memory
 *    ring buffer (4 input + 4 output slots, 32-byte LE control packets), pipelined non-blocking
 *    submit/receive with backpressure + instant seek/flush + dynamic bitrate/IDR reconfig,
 *    and MODE_TRANSCODE (native Android MediaExtractor -> MediaCodec -> MediaMuxer pipeline
 *    with zero-copy audio track passthrough).
 */
class MediaCodecVaServer(private val context: Context) {

    data class CodecEntry(
        val name: String,
        val mime: String,
        val isEncoder: Boolean,
        val isHardware: Boolean,
        val isVendor: Boolean,
        val isLowLatency: Boolean,
        val maxWidth: Int,
        val maxHeight: Int,
        val maxBitrate: Int
    )

    private val running = AtomicBoolean(false)
    private val activeSessions = AtomicInteger(0)
    private val sessionSeq = AtomicInteger(0)
    private val activeClientSockets = ConcurrentHashMap.newKeySet<LocalSocket>()
    private var acceptJob: Job? = null
    private var listenerSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    @Volatile private var activeSockFile: File? = null
    @Volatile private var activeRuntimeDir: File? = null
    @Volatile private var activeRootfsDir: File? = null
    @Volatile private var catalogCache: List<CodecEntry> = emptyList()

    fun isRunning(): Boolean = running.get()
    fun activeSessionCount(): Int = activeSessions.get()
    fun discoveredCodecs(): List<CodecEntry> = catalogCache

    fun start(
        scope: CoroutineScope,
        onLog: (String) -> Unit,
        targetRuntimeDir: File = EntropicContracts.entropicRuntimeDir(context),
        targetRootfsDir: File? = null
    ) {
        if (running.get()) stop()
        if (!running.compareAndSet(false, true)) return

        targetRuntimeDir.mkdirs()
        activeRuntimeDir = targetRuntimeDir
        activeRootfsDir = targetRootfsDir
        cleanupStaleRings(targetRuntimeDir)

        val codecs = probeAllDeviceCodecs()
        catalogCache = codecs
        writeCodecManifest(File(targetRuntimeDir, CAPS_FILE_NAME), codecs)

        val sockFile = File(targetRuntimeDir, EntropicContracts.SOCKET_VAAPI)
        activeSockFile = sockFile
        if (sockFile.exists()) sockFile.delete()

        val server = runCatching {
            val raw = LocalSocket(LocalSocket.SOCKET_STREAM)
            raw.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.chmod(sockFile.absolutePath, 0x1B6)
            Os.listen(raw.fileDescriptor, 32)
            listenerSocket = raw
            LocalServerSocket(raw.fileDescriptor)
        }.getOrElse { err ->
            running.set(false)
            onLog("[VAAPI:ERR] Failed to bind ${sockFile.absolutePath}: ${err.message}")
            return
        }

        serverSocket = server
        val hwDec = codecs.count { it.isHardware && !it.isEncoder }
        val hwEnc = codecs.count { it.isHardware && it.isEncoder }
        onLog(
            "[VAAPI] Universal Codec Engine v4 (SHM + v3 compat) listening at /tmp/entropic/${EntropicContracts.SOCKET_VAAPI} " +
                "(HW: ${hwDec} dec / ${hwEnc} enc, total=${codecs.size} across all MIME types)"
        )

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && running.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                activeClientSockets.add(client)
                launch(Dispatchers.IO) {
                    handleClient(client, onLog)
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        acceptJob?.cancel()
        acceptJob = null
        activeClientSockets.forEach { sock -> runCatching { sock.close() } }
        activeClientSockets.clear()
        runCatching { serverSocket?.close() }
        runCatching { listenerSocket?.close() }
        serverSocket = null
        listenerSocket = null
        runCatching { (activeSockFile ?: File(EntropicContracts.entropicRuntimeDir(context), EntropicContracts.SOCKET_VAAPI)).delete() }
        activeRuntimeDir?.let { cleanupStaleRings(it) }
        activeSockFile = null
    }

    private fun cleanupStaleRings(dir: File) {
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith("va-shm-") && f.name.endsWith(".ring")) {
                    f.delete()
                }
            }
        }
    }

    // ==================== FULL-DEVICE CODEC DISCOVERY ====================

    private fun probeAllDeviceCodecs(): List<CodecEntry> {
        val list = ArrayList<CodecEntry>()
        runCatching {
            val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in all) {
                if (info.isAlias) continue
                val lname = info.name.lowercase()
                if (lname.endsWith(".secure") || lname.contains(".secure.")) continue
                val isHw = info.isHardwareAccelerated && !info.isSoftwareOnly
                val isVendor = info.isVendor
                val isLowLat = lname.contains("low_latency") || lname.contains("lowlatency")
                for (mime in info.supportedTypes) {
                    val lowerMime = mime.lowercase()
                    if (!lowerMime.startsWith("video/") && !lowerMime.startsWith("audio/")) continue
                    var maxW = 0
                    var maxH = 0
                    var maxBr = 0
                    runCatching {
                        val caps = info.getCapabilitiesForType(mime)
                        val vcaps = caps.videoCapabilities
                        if (vcaps != null) {
                            maxW = vcaps.supportedWidths.upper
                            maxH = vcaps.supportedHeights.upper
                            maxBr = vcaps.bitrateRange.upper
                        }
                        val acaps = caps.audioCapabilities
                        if (acaps != null) {
                            maxBr = acaps.bitrateRange.upper
                        }
                    }
                    list += CodecEntry(
                        name = info.name,
                        mime = lowerMime,
                        isEncoder = info.isEncoder,
                        isHardware = isHw,
                        isVendor = isVendor,
                        isLowLatency = isLowLat,
                        maxWidth = maxW,
                        maxHeight = maxH,
                        maxBitrate = maxBr
                    )
                }
            }
        }
        return list
    }

    private fun writeCodecManifest(outFile: File, codecs: List<CodecEntry>) {
        runCatching {
            val root = JSONObject()
            root.put("protocol_versions", JSONArray(listOf(3, 4)))
            root.put("socket", "/tmp/entropic/${EntropicContracts.SOCKET_VAAPI}")
            val arr = JSONArray()
            for (c in codecs) {
                val obj = JSONObject()
                obj.put("name", c.name)
                obj.put("mime", c.mime)
                obj.put("encoder", c.isEncoder)
                obj.put("hardware", c.isHardware)
                obj.put("vendor", c.isVendor)
                obj.put("low_latency", c.isLowLatency)
                if (c.maxWidth > 0) {
                    obj.put("max_width", c.maxWidth)
                    obj.put("max_height", c.maxHeight)
                }
                if (c.maxBitrate > 0) obj.put("max_bitrate", c.maxBitrate)
                arr.put(obj)
            }
            root.put("codecs", arr)
            val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
            tmp.writeText(root.toString(2))
            tmp.renameTo(outFile)
            runCatching { Os.chmod(outFile.absolutePath, 0x1A4) }
        }
    }

    private fun rankedCodecsFor(
        mime: String,
        isEncoder: Boolean,
        width: Int,
        height: Int,
        preferLowLatency: Boolean
    ): List<CodecEntry> {
        val candidates = catalogCache.filter {
            it.isEncoder == isEncoder && it.mime.equals(mime, ignoreCase = true)
        }
        return candidates.sortedByDescending { c ->
            var score = 0
            if (c.isHardware) score += 1000
            if (c.isVendor) score += 200
            if (preferLowLatency && c.isLowLatency) score += 120
            if (!preferLowLatency && c.isLowLatency) score -= 40
            if (width > 0 && height > 0 && c.maxWidth >= width && c.maxHeight >= height) score += 80
            score
        }
    }

    // ==================== CLIENT DISPATCHER ====================

    private fun handleClient(client: LocalSocket, onLog: (String) -> Unit) {
        val sessionNum = sessionSeq.incrementAndGet()
        activeSessions.incrementAndGet()
        try {
            val input = DataInputStream(BufferedInputStream(client.inputStream, 65536))
            val output = DataOutputStream(BufferedOutputStream(client.outputStream, 65536))

            val magic = input.readInt() // Big-endian peek
            when (magic) {
                HELLO_MAGIC_V3 -> handleV3Session(sessionNum, input, output, onLog)
                HELLO_MAGIC_V4 -> handleV4Session(sessionNum, input, output, onLog)
                else -> onLog("[VAAPI:WARN] Session #$sessionNum invalid magic 0x${magic.toString(16)}")
            }
        } catch (_: EOFException) {
            // Normal client disconnect
        } catch (err: Throwable) {
            if (running.get()) {
                onLog("[VAAPI:WARN] Session #$sessionNum ended: ${err.message}")
            }
        } finally {
            activeClientSockets.remove(client)
            runCatching { client.close() }
            activeSessions.decrementAndGet()
        }
    }

    // ==================== PROTOCOL V3 (termuxva_drv_video.so COMPAT, UPGRADED) ====================

    private fun handleV3Session(
        sessionNum: Int,
        input: DataInputStream,
        output: DataOutputStream,
        onLog: (String) -> Unit
    ) {
        var codec: MediaCodec? = null
        try {
            val version = input.readInt()
            val mode = input.readInt()
            val codecId = input.readInt()
            val width = input.readInt().coerceIn(64, 4096)
            val height = input.readInt().coerceIn(64, 4096)

            val mime = mapCodecMime(codecId)
            if (mime == null) {
                writeV3HandshakeReply(output, STATUS_UNSUPPORTED, XFER_INLINE, width, height)
                return
            }

            val opened = if (mode == MODE_ENCODE) {
                openVideoEncoder(mime, width, height, fps = 30, reqBitrate = 0, iFrameSec = 2, cbr = false, maxSpeed = false)
            } else {
                openVideoDecoder(mime, width, height, lowLatency = true, maxSpeed = false, csd = null)
            }

            if (opened == null) {
                writeV3HandshakeReply(output, STATUS_INIT_FAIL, XFER_INLINE, width, height)
                return
            }

            codec = opened.codec
            codec.start()
            writeV3HandshakeReply(output, STATUS_OK, XFER_INLINE, width, height)
            onLog(
                "[VAAPI] v$version #$sessionNum ${if (mode == MODE_ENCODE) "ENC" else "DEC"} " +
                    "$mime ${width}x${height} via ${opened.codecName} (hw=${opened.isHardware})"
            )

            if (mode == MODE_ENCODE) {
                runV3EncodeLoop(codec, opened.colorFormat, input, output, width, height)
            } else {
                runV3DecodeLoop(codec, mime, input, output, width, height)
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    private fun writeV3HandshakeReply(
        output: DataOutputStream,
        status: Int,
        actualXfer: Int,
        width: Int,
        height: Int
    ) {
        output.writeInt(HELLO_MAGIC_V3)
        output.writeInt(PROTOCOL_VERSION_V3)
        output.writeInt(status)
        output.writeInt(actualXfer)
        output.writeInt(width)
        output.writeInt(height)
        output.flush()
    }

    private fun runV3DecodeLoop(
        codec: MediaCodec,
        mime: String,
        input: DataInputStream,
        output: DataOutputStream,
        reqWidth: Int,
        reqHeight: Int
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        var outWidth = reqWidth
        var outHeight = reqHeight
        var outStride = reqWidth
        var outSliceHeight = reqHeight
        var cropLeft = 0
        var cropTop = 0
        var inScratch = ByteArray(256 * 1024)
        var nv12Scratch = ByteArray((reqWidth * reqHeight * 3) / 2)

        while (running.get()) {
            val packetLen = input.readInt()
            if (packetLen < 0) break
            val ptsUs = input.readLong()
            if (packetLen > inScratch.size) {
                inScratch = ByteArray(packetLen.coerceAtLeast(inScratch.size * 2))
            }
            if (packetLen > 0) input.readFully(inScratch, 0, packetLen)

            val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex >= 0) {
                val inBuf = codec.getInputBuffer(inIndex)
                inBuf?.clear()
                if (packetLen > 0) inBuf?.put(inScratch, 0, packetLen)
                val flags = when {
                    packetLen == 0 -> MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    isPureCodecConfigPacket(mime, inScratch, packetLen) -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    else -> 0
                }
                codec.queueInputBuffer(inIndex, 0, packetLen, ptsUs, flags)
            }

            // Loop past INFO_OUTPUT_FORMAT_CHANGED so we never stall returning an empty dummy frame
            var sentReply = false
            for (attempt in 0 until 4) {
                val waitUs = if (attempt == 0) TIMEOUT_US else 2_000L
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, waitUs)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        val parsed = parseOutputVideoFormat(fmt, outWidth, outHeight)
                        outWidth = parsed.width
                        outHeight = parsed.height
                        outStride = parsed.stride
                        outSliceHeight = parsed.sliceHeight
                        cropLeft = parsed.cropLeft
                        cropTop = parsed.cropTop
                        val need = (outWidth * outHeight * 3) / 2
                        if (nv12Scratch.size < need) nv12Scratch = ByteArray(need)
                        continue
                    }
                    outIndex >= 0 -> {
                        val outSize = (outWidth * outHeight * 3) / 2
                        if (nv12Scratch.size < outSize) nv12Scratch = ByteArray(outSize)
                        val written = extractDecodedFrameToArray(
                            codec, outIndex, bufferInfo, outWidth, outHeight,
                            outStride, outSliceHeight, cropLeft, cropTop,
                            nv12Scratch, wantI420 = false
                        )
                        codec.releaseOutputBuffer(outIndex, false)
                        output.writeInt(written)
                        output.writeLong(bufferInfo.presentationTimeUs)
                        if (written > 0) output.write(nv12Scratch, 0, written)
                        output.flush()
                        sentReply = true
                        break
                    }
                    else -> break
                }
            }
            if (!sentReply) {
                output.writeInt(0)
                output.writeLong(ptsUs)
                output.flush()
            }
        }
    }

    private fun runV3EncodeLoop(
        codec: MediaCodec,
        encoderColorFormat: Int,
        input: DataInputStream,
        output: DataOutputStream,
        width: Int,
        height: Int
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        val expectedNv12Size = (width * height * 3) / 2
        val (encStride, encSlice) = queryEncoderInputLayout(codec, width, height)
        var inScratch = ByteArray(expectedNv12Size)
        var outScratch = ByteArray(256 * 1024)

        while (running.get()) {
            val frameLen = input.readInt()
            if (frameLen < 0) break
            val ptsUs = input.readLong()
            if (frameLen > inScratch.size) inScratch = ByteArray(frameLen)
            if (frameLen > 0) input.readFully(inScratch, 0, frameLen)

            val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex >= 0) {
                if (frameLen == 0) {
                    codec.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    val copyLen = writeRawVideoFrameToEncoder(
                        codec, inIndex, encoderColorFormat,
                        ByteBuffer.wrap(inScratch, 0, frameLen),
                        frameLen, width, height, srcIsI420 = false,
                        encStride = encStride, encSliceHeight = encSlice
                    )
                    codec.queueInputBuffer(inIndex, 0, copyLen, ptsUs, 0)
                }
            }

            var sentReply = false
            for (attempt in 0 until 4) {
                val waitUs = if (attempt == 0) TIMEOUT_US else 2_000L
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, waitUs)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                    outIndex >= 0 -> {
                        val sz = bufferInfo.size.coerceAtLeast(0)
                        if (sz > outScratch.size) outScratch = ByteArray(sz)
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && sz > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + sz)
                            outBuf.get(outScratch, 0, sz)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        output.writeInt(sz)
                        output.writeLong(bufferInfo.presentationTimeUs)
                        if (sz > 0) output.write(outScratch, 0, sz)
                        output.flush()
                        sentReply = true
                        break
                    }
                    else -> break
                }
            }
            if (!sentReply) {
                output.writeInt(0)
                output.writeLong(ptsUs)
                output.flush()
            }
        }
    }

    // ==================== PROTOCOL V4 ("EVA4" ZERO-COPY SHM RING + TRANSCODE) ====================

    private fun handleV4Session(
        sessionNum: Int,
        input: DataInputStream,
        output: DataOutputStream,
        onLog: (String) -> Unit
    ) {
        // Read 64-byte little-endian open request header
        val reqHdr = ByteArray(64)
        input.readFully(reqHdr)
        val hb = ByteBuffer.wrap(reqHdr).order(ByteOrder.LITTLE_ENDIAN)
        val version = hb.getInt(0)
        val mode = hb.getInt(4)
        val codecId = hb.getInt(8)
        val reqWidth = hb.getInt(12)
        val reqHeight = hb.getInt(16)
        val reqFps = hb.getInt(20).coerceIn(1, 240)
        val reqBitrate = hb.getInt(24)
        val reqFlags = hb.getInt(28)
        val sampleRate = hb.getInt(32).coerceIn(8000, 192000)
        val channels = hb.getInt(36).coerceIn(1, 8)
        val iFrameSec = hb.getInt(40)
        val mimeLen = hb.getInt(44).coerceIn(0, 256)
        val csdLen = hb.getInt(48).coerceIn(0, 65536)
        val srcPathLen = hb.getInt(52).coerceIn(0, 4096)
        val dstPathLen = hb.getInt(56).coerceIn(0, 4096)

        val customMime = if (mimeLen > 0) {
            val b = ByteArray(mimeLen); input.readFully(b); String(b, Charsets.UTF_8).trim()
        } else ""
        val initialCsd = if (csdLen > 0) {
            val b = ByteArray(csdLen); input.readFully(b); b
        } else null
        val srcPathGuest = if (srcPathLen > 0) {
            val b = ByteArray(srcPathLen); input.readFully(b); String(b, Charsets.UTF_8).trim()
        } else ""
        val dstPathGuest = if (dstPathLen > 0) {
            val b = ByteArray(dstPathLen); input.readFully(b); String(b, Charsets.UTF_8).trim()
        } else ""

        if (version != PROTOCOL_VERSION_V4) {
            writeV4OpenResp(output, STATUS_UNSUPPORTED, 0, 0, 0, 0, 0, 0, false, 0, 0, "", "")
            return
        }

        if (mode == MODE_CAPS) {
            val capsName = CAPS_FILE_NAME
            writeV4OpenResp(output, STATUS_OK, 0, 0, 0, 0, 0, 0, true, catalogCache.size, 0, capsName, "entropic-v4")
            return
        }

        val mime = if (codecId == CODEC_BY_MIME && customMime.isNotBlank()) {
            normalizeMimeAlias(customMime)
        } else {
            mapCodecMime(codecId) ?: normalizeMimeAlias(customMime)
        }
        if (mime.isNullOrBlank()) {
            writeV4OpenResp(output, STATUS_UNSUPPORTED, 0, 0, 0, 0, 0, 0, false, 0, 0, "", "")
            return
        }

        if (mode == MODE_TRANSCODE) {
            runV4Transcode(
                sessionNum, mime, reqWidth, reqHeight, reqFps, reqBitrate,
                iFrameSec, reqFlags, srcPathGuest, dstPathGuest, output, onLog
            )
            return
        }

        val isAudio = mime.startsWith("audio/")
        val lowLatency = (reqFlags and FLAG_LOW_LATENCY) != 0
        val maxSpeed = (reqFlags and FLAG_MAX_SPEED) != 0
        val outI420 = (reqFlags and FLAG_OUT_I420) != 0
        val inI420 = (reqFlags and FLAG_IN_I420) != 0
        val cbr = (reqFlags and FLAG_CBR) != 0

        val width = if (isAudio) 0 else reqWidth.coerceIn(64, 4096)
        val height = if (isAudio) 0 else reqHeight.coerceIn(64, 4096)

        val opened = when {
            isAudio && mode == MODE_ENCODE -> openAudioEncoder(mime, sampleRate, channels, reqBitrate)
            isAudio -> openAudioDecoder(mime, sampleRate, channels, initialCsd)
            mode == MODE_ENCODE -> openVideoEncoder(mime, width, height, reqFps, reqBitrate, iFrameSec, cbr, maxSpeed)
            else -> openVideoDecoder(mime, width, height, lowLatency, maxSpeed, initialCsd)
        }

        if (opened == null) {
            writeV4OpenResp(output, STATUS_INIT_FAIL, 0, 0, 0, 0, 0, 0, false, 0, 0, "", "")
            return
        }

        val rtDir = activeRuntimeDir ?: EntropicContracts.entropicRuntimeDir(context)
        val ringName = "va-shm-$sessionNum.ring"
        val ringFile = File(rtDir, ringName)

        // Size slots generously: raw video frames need W*H*3/2 (plus headroom for resolution changes)
        val rawFrameBytes = if (isAudio) {
            256 * 1024
        } else {
            // Allow up to 16px alignment + modest dynamic resolution growth without re-mapping
            align4K(((width + 64) * (height + 64) * 3) / 2)
        }
        val pktBytes = if (isAudio) 128 * 1024 else align4K(maxOf(2 * 1024 * 1024, (width * height) / 2))
        val inSlotBytes = if (mode == MODE_ENCODE) rawFrameBytes else pktBytes
        val outSlotBytes = if (mode == MODE_ENCODE) pktBytes else rawFrameBytes
        val inBaseOffset = 4096
        val outBaseOffset = inBaseOffset + V4_IN_SLOTS * inSlotBytes
        val totalRingBytes = outBaseOffset.toLong() + V4_OUT_SLOTS.toLong() * outSlotBytes.toLong()

        var raf: RandomAccessFile? = null
        var channel: FileChannel? = null
        var ringMap: MappedByteBuffer? = null
        val codec = opened.codec

        try {
            raf = RandomAccessFile(ringFile, "rw")
            raf.setLength(totalRingBytes)
            runCatching { Os.chmod(ringFile.absolutePath, 0x1B6) }
            channel = raf.channel
            ringMap = channel.map(FileChannel.MapMode.READ_WRITE, 0L, totalRingBytes)
            ringMap.order(ByteOrder.LITTLE_ENDIAN)

            codec.start()
            writeV4OpenResp(
                output = output,
                status = STATUS_OK,
                inSlots = V4_IN_SLOTS,
                outSlots = V4_OUT_SLOTS,
                inSlotBytes = inSlotBytes,
                outSlotBytes = outSlotBytes,
                inBaseOffset = inBaseOffset,
                outBaseOffset = outBaseOffset,
                isHardware = opened.isHardware,
                actualWidth = width,
                actualHeight = height,
                ringName = ringName,
                codecName = opened.codecName
            )

            onLog(
                "[VAAPI:v4] #$sessionNum ${if (mode == MODE_ENCODE) "ENC" else "DEC"} $mime " +
                    "${if (isAudio) "${sampleRate}Hz/${channels}ch" else "${width}x${height}@${reqFps}fps"} " +
                    "via ${opened.codecName} (hw=${opened.isHardware}, ring=${totalRingBytes / 1024}KB)"
            )

            runV4ShmLoop(
                codec = codec,
                mime = mime,
                isAudio = isAudio,
                isEncode = (mode == MODE_ENCODE),
                encoderColorFormat = opened.colorFormat,
                initWidth = width,
                initHeight = height,
                inI420 = inI420,
                outI420 = outI420,
                initialCsd = initialCsd,
                ringMap = ringMap,
                inBaseOffset = inBaseOffset,
                inSlotBytes = inSlotBytes,
                outBaseOffset = outBaseOffset,
                outSlotBytes = outSlotBytes,
                input = input,
                output = output
            )
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { channel?.close() }
            runCatching { raf?.close() }
            runCatching { ringFile.delete() }
        }
    }

    private fun runV4ShmLoop(
        codec: MediaCodec,
        mime: String,
        isAudio: Boolean,
        isEncode: Boolean,
        encoderColorFormat: Int,
        initWidth: Int,
        initHeight: Int,
        inI420: Boolean,
        outI420: Boolean,
        initialCsd: ByteArray?,
        ringMap: MappedByteBuffer,
        inBaseOffset: Int,
        inSlotBytes: Int,
        outBaseOffset: Int,
        outSlotBytes: Int,
        input: DataInputStream,
        output: DataOutputStream
    ) {
        val cmdRaw = ByteArray(32)
        val cmdBuf = ByteBuffer.wrap(cmdRaw).order(ByteOrder.LITTLE_ENDIAN)
        val respRaw = ByteArray(32)
        val respBuf = ByteBuffer.wrap(respRaw).order(ByteOrder.LITTLE_ENDIAN)
        val info = MediaCodec.BufferInfo()

        var outWidth = initWidth
        var outHeight = initHeight
        var outStride = initWidth
        var outSliceHeight = initHeight
        var cropLeft = 0
        var cropTop = 0
        var cachedCsd: ByteArray? = initialCsd
        var csdProbeBuf = ByteArray(4096)
        val (encStride, encSlice) = if (isEncode && !isAudio) {
            queryEncoderInputLayout(codec, initWidth, initHeight)
        } else {
            Pair(initWidth, initHeight)
        }

        fun sendResp(
            status: Int,
            outSlot: Int,
            byteLen: Int,
            flags: Int,
            w: Int,
            h: Int,
            ptsUs: Long
        ) {
            respBuf.putInt(0, status)
            respBuf.putInt(4, outSlot)
            respBuf.putInt(8, byteLen)
            respBuf.putInt(12, flags)
            respBuf.putInt(16, w)
            respBuf.putInt(20, h)
            respBuf.putLong(24, ptsUs)
            output.write(respRaw)
            output.flush()
        }

        fun drainOneOutput(
            targetOutSlot: Int,
            waitUs: Long,
            extraFlags: Int
        ): Boolean {
            val slotIdx = targetOutSlot.coerceIn(0, V4_OUT_SLOTS - 1)
            for (attempt in 0 until 6) {
                val t = if (attempt == 0) waitUs else 1_000L
                val outIdx = codec.dequeueOutputBuffer(info, t)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!isAudio && !isEncode) {
                            val parsed = parseOutputVideoFormat(codec.outputFormat, outWidth, outHeight)
                            outWidth = parsed.width
                            outHeight = parsed.height
                            outStride = parsed.stride
                            outSliceHeight = parsed.sliceHeight
                            cropLeft = parsed.cropLeft
                            cropTop = parsed.cropTop
                        }
                        continue
                    }
                    outIdx >= 0 -> {
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val isCsd = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val outOff = outBaseOffset + slotIdx * outSlotBytes
                        var written = 0

                        if (info.size > 0) {
                            if (!isAudio && !isEncode) {
                                written = extractDecodedFrameToDirect(
                                    codec, outIdx, info, outWidth, outHeight,
                                    outStride, outSliceHeight, cropLeft, cropTop,
                                    ringMap, outOff, outSlotBytes, wantI420 = outI420
                                )
                            } else {
                                val src = codec.getOutputBuffer(outIdx)
                                if (src != null) {
                                    val len = minOf(info.size, outSlotBytes)
                                    val dup = src.duplicate()
                                    dup.position(info.offset)
                                    dup.limit(info.offset + len)
                                    val dst = ringMap.duplicate()
                                    dst.position(outOff)
                                    dst.put(dup)
                                    written = len
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)

                        var rFlags = extraFlags
                        if (isCsd) rFlags = rFlags or RESP_FLAG_CSD
                        if (isKey) rFlags = rFlags or RESP_FLAG_KEYFRAME
                        val status = if (isEos && written == 0) V4_RESP_EOS else V4_RESP_FRAME_READY
                        if (isEos && written > 0) rFlags = rFlags or RESP_FLAG_EOS_TRAILING
                        sendResp(status, slotIdx, written, rFlags, outWidth, outHeight, info.presentationTimeUs)
                        return true
                    }
                    else -> return false
                }
            }
            return false
        }

        while (running.get()) {
            input.readFully(cmdRaw)
            val cmd = cmdBuf.getInt(0)
            val inSlot = cmdBuf.getInt(4).coerceIn(0, V4_IN_SLOTS - 1)
            val outSlot = cmdBuf.getInt(8).coerceIn(0, V4_OUT_SLOTS - 1)
            val byteLen = cmdBuf.getInt(12).coerceAtLeast(0)
            val flags = cmdBuf.getInt(16)
            val timeoutUs = cmdBuf.getInt(20).toLong().coerceIn(0L, 250_000L)
            val ptsUs = cmdBuf.getLong(24)

            when (cmd) {
                CMD_CLOSE -> {
                    sendResp(V4_RESP_ACK, 0, 0, 0, outWidth, outHeight, ptsUs)
                    break
                }
                CMD_FLUSH -> {
                    codec.flush()
                    // Re-inject cached SPS/PPS/VPS so Qualcomm decoder latches immediately on seek
                    val csd = cachedCsd
                    if (csd != null && csd.isNotEmpty() && !isEncode) {
                        val idx = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (idx >= 0) {
                            val ib = codec.getInputBuffer(idx)
                            if (ib != null) {
                                val n = minOf(csd.size, ib.capacity())
                                ib.clear()
                                ib.put(csd, 0, n)
                                codec.queueInputBuffer(idx, 0, n, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                            }
                        }
                    }
                    sendResp(V4_RESP_ACK, 0, 0, 0, outWidth, outHeight, ptsUs)
                }
                CMD_RECONFIG -> {
                    val params = Bundle()
                    if (byteLen > 0) {
                        params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, byteLen)
                    }
                    if ((flags and CMD_FLAG_REQUEST_IDR) != 0) {
                        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    runCatching { codec.setParameters(params) }
                    sendResp(V4_RESP_ACK, 0, 0, 0, outWidth, outHeight, ptsUs)
                }
                CMD_POLL_OUT -> {
                    if (!drainOneOutput(outSlot, timeoutUs, 0)) {
                        sendResp(V4_RESP_NEED_MORE, outSlot, 0, 0, outWidth, outHeight, ptsUs)
                    }
                }
                CMD_EOS -> {
                    val idx = codec.dequeueInputBuffer(50_000L)
                    if (idx >= 0) {
                        codec.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    if (!drainOneOutput(outSlot, maxOf(timeoutUs, 25_000L), RESP_FLAG_INPUT_CONSUMED)) {
                        sendResp(V4_RESP_EOS, outSlot, 0, RESP_FLAG_INPUT_CONSUMED, outWidth, outHeight, ptsUs)
                    }
                }
                CMD_SUBMIT -> {
                    val copyBytes = minOf(byteLen, inSlotBytes)
                    val inOff = inBaseOffset + inSlot * inSlotBytes
                    val inIdx = codec.dequeueInputBuffer(if ((flags and CMD_FLAG_WAIT_OUTPUT) != 0) 10_000L else 2_000L)
                    var consumedFlag = 0

                    if (inIdx >= 0) {
                        if (isEncode && !isAudio) {
                            val srcSlice = ringMap.duplicate()
                            srcSlice.position(inOff)
                            srcSlice.limit(inOff + copyBytes)
                            val qLen = writeRawVideoFrameToEncoder(
                                codec, inIdx, encoderColorFormat, srcSlice, copyBytes,
                                initWidth, initHeight, srcIsI420 = inI420,
                                encStride = encStride, encSliceHeight = encSlice
                            )
                            val mcFlags = if ((flags and CMD_FLAG_KEYFRAME) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            codec.queueInputBuffer(inIdx, 0, qLen, ptsUs, mcFlags)
                        } else {
                            val dstBuf = codec.getInputBuffer(inIdx)
                            var qLen = 0
                            var mcFlags = 0
                            if (dstBuf != null && copyBytes > 0) {
                                dstBuf.clear()
                                qLen = minOf(copyBytes, dstBuf.capacity())
                                val srcSlice = ringMap.duplicate()
                                srcSlice.position(inOff)
                                srcSlice.limit(inOff + qLen)
                                dstBuf.put(srcSlice)

                                if (!isEncode && !isAudio) {
                                    val probeLen = minOf(qLen, csdProbeBuf.size)
                                    val pSlice = ringMap.duplicate()
                                    pSlice.position(inOff)
                                    pSlice.get(csdProbeBuf, 0, probeLen)
                                    if ((flags and CMD_FLAG_CODEC_CONFIG) != 0 ||
                                        isPureCodecConfigPacket(mime, csdProbeBuf, probeLen)
                                    ) {
                                        mcFlags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                        cachedCsd = csdProbeBuf.copyOf(probeLen)
                                    }
                                } else if ((flags and CMD_FLAG_CODEC_CONFIG) != 0) {
                                    mcFlags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                }
                            }
                            codec.queueInputBuffer(inIdx, 0, qLen, ptsUs, mcFlags)
                        }
                        consumedFlag = RESP_FLAG_INPUT_CONSUMED
                    }

                    // Immediately try to harvest a ready output frame in the same round-trip (zero wasted latency)
                    val outWait = when {
                        consumedFlag == 0 -> 15_000L // Backpressure: drain an output to unblock input queue
                        (flags and CMD_FLAG_WAIT_OUTPUT) != 0 -> maxOf(timeoutUs, 15_000L)
                        else -> timeoutUs // 0 = non-blocking pipelined harvest!
                    }
                    if (!drainOneOutput(outSlot, outWait, consumedFlag)) {
                        sendResp(V4_RESP_NEED_MORE, outSlot, 0, consumedFlag, outWidth, outHeight, ptsUs)
                    }
                }
                else -> {
                    sendResp(V4_RESP_ERROR, 0, 0, 0, outWidth, outHeight, ptsUs)
                }
            }
        }
    }

    // ==================== NATIVE ANDROID HARDWARE TRANSCODER (MODE_TRANSCODE) ====================

    private fun runV4Transcode(
        sessionNum: Int,
        targetMime: String,
        reqWidth: Int,
        reqHeight: Int,
        reqFps: Int,
        reqBitrate: Int,
        iFrameSec: Int,
        reqFlags: Int,
        srcPathGuest: String,
        dstPathGuest: String,
        output: DataOutputStream,
        onLog: (String) -> Unit
    ) {
        val srcFile = resolveGuestPathToHost(srcPathGuest)
        val dstFile = resolveGuestPathToHost(dstPathGuest)
        if (srcFile == null || !srcFile.isFile || dstFile == null) {
            onLog("[VAAPI:XCODE:ERR] Invalid path src='$srcPathGuest' dst='$dstPathGuest'")
            writeV4OpenResp(output, STATUS_IO_ERR, 0, 0, 0, 0, 0, 0, false, 0, 0, "", "")
            return
        }
        dstFile.parentFile?.mkdirs()

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var encSurface: Surface? = null
        var muxer: MediaMuxer? = null

        try {
            val ext = MediaExtractor()
            extractor = ext
            ext.setDataSource(srcFile.absolutePath)

            var videoTrack = -1
            var audioTrack = -1
            var foundVideoFmt: MediaFormat? = null
            var foundAudioFmt: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (videoTrack < 0 && m.startsWith("video/")) {
                    videoTrack = i
                    foundVideoFmt = fmt
                } else if (audioTrack < 0 && m.startsWith("audio/")) {
                    audioTrack = i
                    foundAudioFmt = fmt
                }
            }
            val srcVideoFmt = foundVideoFmt
            val srcAudioFmt = foundAudioFmt
            if (videoTrack < 0 || srcVideoFmt == null) {
                writeV4OpenResp(output, STATUS_UNSUPPORTED, 0, 0, 0, 0, 0, 0, false, 0, 0, "", "")
                return
            }

            val srcMime = srcVideoFmt.getString(MediaFormat.KEY_MIME) ?: return
            val srcW = srcVideoFmt.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = srcVideoFmt.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (srcVideoFmt.containsKey(MediaFormat.KEY_DURATION)) {
                srcVideoFmt.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else 1L
            val srcFps = if (srcVideoFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { srcVideoFmt.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30)
            } else 30

            val outW = (if (reqWidth > 0) reqWidth else srcW).coerceIn(64, 4096) and 0x7FFFFFFE
            val outH = (if (reqHeight > 0) reqHeight else srcH).coerceIn(64, 4096) and 0x7FFFFFFE
            val outFps = if (reqFps > 0) reqFps else srcFps.coerceIn(15, 120)
            val cbr = (reqFlags and FLAG_CBR) != 0
            val copyAudio = (reqFlags and FLAG_COPY_AUDIO) != 0 && audioTrack >= 0 && srcAudioFmt != null

            // Zero-copy VPU-to-VPU Surface handoff when resolution matches 1:1 (no CPU YUV copy at all!)
            var openedDec: OpenedCodec? = null
            var openedEnc: OpenedCodec? = null
            var useSurfacePath = false
            if (outW == srcW && outH == srcH) {
                val surfEnc = openVideoEncoderSurface(targetMime, outW, outH, outFps, reqBitrate, iFrameSec, cbr, maxSpeed = true)
                if (surfEnc != null) {
                    val encCandidate = surfEnc.first
                    val surface = surfEnc.second
                    val decCandidate = openVideoDecoderFromFormat(
                        srcMime, srcVideoFmt, srcW, srcH,
                        preferLowLatency = false, outputSurface = surface, maxSpeed = true
                    )
                    if (decCandidate != null) {
                        val encCodec = encCandidate.codec
                        val decCodec = decCandidate.codec
                        val startedOk = runCatching {
                            encCodec.start()
                            decCodec.start()
                        }.isSuccess
                        if (startedOk) {
                            openedDec = decCandidate
                            openedEnc = encCandidate
                            encSurface = surface
                            useSurfacePath = true
                        } else {
                            runCatching { decCodec.release() }
                            runCatching { encCodec.release() }
                            runCatching { surface.release() }
                        }
                    } else {
                        runCatching { encCandidate.codec.release() }
                        runCatching { surface.release() }
                    }
                }
            }

            // ByteBuffer fallback (resized transcode or codecs without Surface input support)
            if (!useSurfacePath) {
                val decFallback = openVideoDecoderFromFormat(
                    srcMime, srcVideoFmt, srcW, srcH,
                    preferLowLatency = false, outputSurface = null, maxSpeed = true
                )
                val encFallback = openVideoEncoder(targetMime, outW, outH, outFps, reqBitrate, iFrameSec, cbr, maxSpeed = true)
                if (decFallback == null || encFallback == null) {
                    runCatching { decFallback?.codec?.release() }
                    runCatching { encFallback?.codec?.release() }
                    writeV4OpenResp(output, STATUS_INIT_FAIL, 0, 0, 0, 0, 0, 0, false, 0, 0, "", "")
                    return
                }
                encFallback.codec.start()
                decFallback.codec.start()
                openedDec = decFallback
                openedEnc = encFallback
            }

            val activeDec = openedDec ?: return
            val activeEnc = openedEnc ?: return
            val dec = activeDec.codec
            val enc = activeEnc.codec
            decoder = dec
            encoder = enc

            val muxFormat = when {
                dstFile.name.lowercase().endsWith(".webm") || targetMime == MediaFormat.MIMETYPE_VIDEO_VP9 || targetMime == MediaFormat.MIMETYPE_VIDEO_VP8 ->
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                else -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }
            val mux = MediaMuxer(dstFile.absolutePath, muxFormat)
            muxer = mux
            if (srcVideoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { mux.setOrientationHint(srcVideoFmt.getInteger(MediaFormat.KEY_ROTATION)) }
            }

            val (encStride, encSlice) = if (useSurfacePath) {
                Pair(outW, outH)
            } else {
                queryEncoderInputLayout(enc, outW, outH)
            }

            val codecLabel = "${activeDec.codecName}->${activeEnc.codecName}" + if (useSurfacePath) " [surface]" else ""
            writeV4OpenResp(
                output = output,
                status = STATUS_OK,
                inSlots = 0,
                outSlots = 0,
                inSlotBytes = 0,
                outSlotBytes = 0,
                inBaseOffset = 0,
                outBaseOffset = 0,
                isHardware = activeDec.isHardware && activeEnc.isHardware,
                actualWidth = outW,
                actualHeight = outH,
                ringName = "",
                codecName = codecLabel
            )
            onLog("[VAAPI:XCODE] #$sessionNum ${srcFile.name} (${srcW}x${srcH} $srcMime) -> ${dstFile.name} (${outW}x${outH} $targetMime via $codecLabel)")

            ext.selectTrack(videoTrack)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decOutW = srcW
            var decOutH = srcH
            var decStride = srcW
            var decSlice = srcH
            var decCropL = 0
            var decCropT = 0

            var rawFrameBuf = if (useSurfacePath) ByteArray(0) else ByteArray((srcW * srcH * 3) / 2)
            var scaledFrameBuf = if (useSurfacePath || (outW == srcW && outH == srcH)) rawFrameBuf else ByteArray((outW * outH * 3) / 2)
            var scaleLutSrcW = -1
            var scaleXLut = IntArray(0)
            var scaleUvXLut = IntArray(0)

            var extractorDone = false
            var decDone = false
            var pendingDecOutIdx = -1
            var pendingDecPtsUs = 0L
            var pendingDecSize = 0
            var pendingDecEos = false
            var encEosQueued = false
            var encDone = false
            var muxStarted = false
            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var framesEncoded = 0
            val startMs = SystemClock.elapsedRealtime()
            var lastProgressMs = startMs

            val respRaw = ByteArray(32)
            val respBuf = ByteBuffer.wrap(respRaw).order(ByteOrder.LITTLE_ENDIAN)
            fun emitProgress(status: Int, pct: Int, frames: Int, ptsUs: Long) {
                val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                val fps10 = ((frames * 10_000L) / elapsedMs).toInt()
                respBuf.putInt(0, status)
                respBuf.putInt(4, 0)
                respBuf.putInt(8, pct)
                respBuf.putInt(12, 0)
                respBuf.putInt(16, frames)
                respBuf.putInt(20, fps10)
                respBuf.putLong(24, ptsUs)
                runCatching {
                    output.write(respRaw)
                    output.flush()
                }
            }

            while (running.get() && !encDone) {
                var didWork = false

                // 1. Feed compressed video samples into hardware decoder (keep VPU input queue saturated)
                var fedCount = 0
                while (!extractorDone && fedCount < 4) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val ib = dec.getInputBuffer(inIdx) ?: break
                    val sz = ext.readSampleData(ib, 0)
                    if (sz < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        extractorDone = true
                    } else {
                        val pts = ext.sampleTime
                        val sampleFlags = ext.sampleFlags
                        val mcFlags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else 0
                        dec.queueInputBuffer(inIdx, 0, sz, pts, mcFlags)
                        ext.advance()
                    }
                    didWork = true
                    fedCount++
                }

                // 2. Drain hardware decoder -> hand off to hardware encoder
                if (useSurfacePath) {
                    if (!decDone) {
                        val outIdx = dec.dequeueOutputBuffer(decInfo, 0L)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                didWork = true
                            }
                            outIdx >= 0 -> {
                                didWork = true
                                val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                val doRender = decInfo.size > 0
                                // Zero-copy gralloc/UBWC handoff straight into encoder InputSurface
                                dec.releaseOutputBuffer(outIdx, doRender)
                                if (isEos) {
                                    decDone = true
                                    if (!encEosQueued) {
                                        enc.signalEndOfInputStream()
                                        encEosQueued = true
                                    }
                                }
                            }
                        }
                    }
                } else {
                    if (!decDone && pendingDecOutIdx < 0) {
                        val outIdx = dec.dequeueOutputBuffer(decInfo, 0L)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                didWork = true
                                val p = parseOutputVideoFormat(dec.outputFormat, decOutW, decOutH)
                                decOutW = p.width; decOutH = p.height
                                decStride = p.stride; decSlice = p.sliceHeight
                                decCropL = p.cropLeft; decCropT = p.cropTop
                                val need = (decOutW * decOutH * 3) / 2
                                if (rawFrameBuf.size < need) rawFrameBuf = ByteArray(need)
                            }
                            outIdx >= 0 -> {
                                didWork = true
                                pendingDecOutIdx = outIdx
                                pendingDecPtsUs = decInfo.presentationTimeUs
                                pendingDecSize = decInfo.size
                                pendingDecEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            }
                        }
                    }

                    if (pendingDecOutIdx >= 0) {
                        if (pendingDecSize > 0) {
                            val encInIdx = enc.dequeueInputBuffer(0L)
                            if (encInIdx >= 0) {
                                val written = extractDecodedFrameToArray(
                                    dec, pendingDecOutIdx, decInfo, decOutW, decOutH,
                                    decStride, decSlice, decCropL, decCropT,
                                    rawFrameBuf, wantI420 = false
                                )
                                val feedBuf: ByteArray
                                val feedLen: Int
                                if (decOutW == outW && decOutH == outH) {
                                    feedBuf = rawFrameBuf
                                    feedLen = written
                                } else {
                                    val needScaled = (outW * outH * 3) / 2
                                    if (scaledFrameBuf.size < needScaled) scaledFrameBuf = ByteArray(needScaled)
                                    if (scaleLutSrcW != decOutW) {
                                        val sW = decOutW
                                        val dUvW = outW / 2
                                        val sUvW = sW / 2
                                        scaleXLut = IntArray(outW) { (it * sW) / outW }
                                        scaleUvXLut = IntArray(dUvW) { ((it * sUvW) / dUvW) shl 1 }
                                        scaleLutSrcW = sW
                                    }
                                    scaleNv12Nearest(
                                        rawFrameBuf, decOutW, decOutH,
                                        scaledFrameBuf, outW, outH,
                                        scaleXLut, scaleUvXLut
                                    )
                                    feedBuf = scaledFrameBuf
                                    feedLen = needScaled
                                }
                                val qLen = writeRawVideoFrameToEncoder(
                                    enc, encInIdx, activeEnc.colorFormat,
                                    ByteBuffer.wrap(feedBuf, 0, feedLen), feedLen,
                                    outW, outH, srcIsI420 = false,
                                    encStride = encStride, encSliceHeight = encSlice
                                )
                                enc.queueInputBuffer(encInIdx, 0, qLen, pendingDecPtsUs, 0)
                                dec.releaseOutputBuffer(pendingDecOutIdx, false)
                                pendingDecOutIdx = -1
                                didWork = true
                                if (pendingDecEos) decDone = true
                            }
                        } else {
                            dec.releaseOutputBuffer(pendingDecOutIdx, false)
                            pendingDecOutIdx = -1
                            didWork = true
                            if (pendingDecEos) decDone = true
                        }
                    }

                    if (decDone && !encEosQueued) {
                        val encInIdx = enc.dequeueInputBuffer(0L)
                        if (encInIdx >= 0) {
                            enc.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encEosQueued = true
                            didWork = true
                        }
                    }
                }

                // 3. Drain all ready compressed frames from hardware encoder -> write MediaMuxer
                while (true) {
                    val pollTimeout = if (didWork) 0L else 1_000L
                    val encOutIdx = enc.dequeueOutputBuffer(encInfo, pollTimeout)
                    when {
                        encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            didWork = true
                            if (!muxStarted) {
                                muxVideoTrack = mux.addTrack(enc.outputFormat)
                                if (copyAudio && srcAudioFmt != null) {
                                    muxAudioTrack = runCatching { mux.addTrack(srcAudioFmt) }.getOrDefault(-1)
                                }
                                mux.start()
                                muxStarted = true
                            }
                        }
                        encOutIdx >= 0 -> {
                            didWork = true
                            val ob = enc.getOutputBuffer(encOutIdx)
                            val isCsd = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (ob != null && encInfo.size > 0 && !isCsd && muxStarted && muxVideoTrack >= 0) {
                                ob.position(encInfo.offset)
                                ob.limit(encInfo.offset + encInfo.size)
                                mux.writeSampleData(muxVideoTrack, ob, encInfo)
                                framesEncoded++
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastProgressMs >= 250L) {
                                    lastProgressMs = now
                                    val pct = ((encInfo.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(0, 99)
                                    emitProgress(V4_RESP_PROGRESS, pct, framesEncoded, encInfo.presentationTimeUs)
                                }
                            }
                            enc.releaseOutputBuffer(encOutIdx, false)
                            if (isEos) {
                                encDone = true
                                break
                            }
                        }
                        else -> break
                    }
                }
            }

            // 4. Zero-copy audio track passthrough (compressed packets straight from extractor -> muxer)
            if (muxStarted && muxAudioTrack >= 0 && audioTrack >= 0) {
                ext.unselectTrack(videoTrack)
                ext.selectTrack(audioTrack)
                ext.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (running.get()) {
                    audioBuf.clear()
                    val sz = ext.readSampleData(audioBuf, 0)
                    if (sz < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = sz
                    audioInfo.presentationTimeUs = ext.sampleTime.coerceAtLeast(0L)
                    audioInfo.flags = if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    mux.writeSampleData(muxAudioTrack, audioBuf, audioInfo)
                    ext.advance()
                }
            }

            if (muxStarted) mux.stop()
            emitProgress(V4_RESP_EOS, 100, framesEncoded, durationUs)
            val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            onLog("[VAAPI:XCODE] #$sessionNum DONE ${framesEncoded} frames in ${elapsedMs}ms (${(framesEncoded * 1000L) / elapsedMs} fps) -> ${dstFile.absolutePath}")
        } catch (err: Throwable) {
            onLog("[VAAPI:XCODE:ERR] #$sessionNum failed: ${err.message}")
            runCatching {
                val errRaw = ByteArray(32)
                ByteBuffer.wrap(errRaw).order(ByteOrder.LITTLE_ENDIAN).putInt(0, V4_RESP_ERROR)
                output.write(errRaw)
                output.flush()
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { encSurface?.release() }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
        }
    }

    private fun resolveGuestPathToHost(guestPath: String): File? {
        if (guestPath.isBlank()) return null
        val clean = guestPath.trim()
        if (clean.startsWith("/sdcard/") || clean.startsWith("/storage/")) {
            return File(clean)
        }
        val rt = activeRuntimeDir
        if (rt != null && clean.startsWith("/tmp/entropic/")) {
            return File(rt, clean.removePrefix("/tmp/entropic/"))
        }
        // Map ~/Pictures|Videos|Downloads|Documents|Music to /sdcard/<AndroidDir> (mirrors ContainerSupervisor binds)
        for ((androidDir, guestName) in ANDROID_MEDIA_BINDS) {
            val prefix = "/home/entropic/$guestName/"
            if (clean.startsWith(prefix)) {
                return File("/sdcard/$androidDir", clean.removePrefix(prefix))
            }
        }
        val rootfs = activeRootfsDir
        if (rootfs != null && clean.startsWith("/")) {
            return File(rootfs, clean.removePrefix("/"))
        }
        return File(clean)
    }

    // ==================== SMART CODEC OPENERS ====================

    private data class OpenedCodec(
        val codec: MediaCodec,
        val codecName: String,
        val isHardware: Boolean,
        val colorFormat: Int
    )

    private fun openVideoDecoder(
        mime: String,
        width: Int,
        height: Int,
        lowLatency: Boolean,
        maxSpeed: Boolean,
        csd: ByteArray?
    ): OpenedCodec? {
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            if (lowLatency) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (maxSpeed) setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (csd != null && csd.isNotEmpty()) {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
        }
        return openVideoDecoderFromFormat(
            mime, format, width, height,
            preferLowLatency = lowLatency, outputSurface = null, maxSpeed = maxSpeed
        )
    }

    private fun openVideoDecoderFromFormat(
        mime: String,
        srcFormat: MediaFormat,
        width: Int,
        height: Int,
        preferLowLatency: Boolean = false,
        outputSurface: Surface? = null,
        maxSpeed: Boolean = false
    ): OpenedCodec? {
        val configuredColorFmt = if (outputSurface != null) {
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        } else {
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }
        fun prepareFormat(allowOperatingRate: Boolean) {
            if (outputSurface != null) {
                srcFormat.removeKey(MediaFormat.KEY_COLOR_FORMAT)
            } else {
                srcFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            }
            srcFormat.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (maxSpeed && allowOperatingRate) {
                srcFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            } else if (!allowOperatingRate) {
                srcFormat.removeKey(MediaFormat.KEY_OPERATING_RATE)
            }
        }

        val ranked = rankedCodecsFor(mime, isEncoder = false, width = width, height = height, preferLowLatency = preferLowLatency)
        for (entry in ranked) {
            val attempts = if (maxSpeed) booleanArrayOf(true, false) else booleanArrayOf(false)
            for (allowOpRate in attempts) {
                var dec: MediaCodec? = null
                val ok = runCatching {
                    val codec = MediaCodec.createByCodecName(entry.name)
                    dec = codec
                    prepareFormat(allowOpRate)
                    codec.configure(srcFormat, outputSurface, null, 0)
                    OpenedCodec(codec, entry.name, entry.isHardware, configuredColorFmt)
                }.getOrNull()
                if (ok != null) return ok
                runCatching { dec?.release() }
            }
        }
        // Last-resort generic MediaCodec lookup
        var dec: MediaCodec? = null
        return runCatching {
            val codec = MediaCodec.createDecoderByType(mime)
            dec = codec
            prepareFormat(allowOperatingRate = false)
            codec.configure(srcFormat, outputSurface, null, 0)
            OpenedCodec(codec, codec.name, false, configuredColorFmt)
        }.getOrElse {
            runCatching { dec?.release() }
            null
        }
    }

    private fun openVideoEncoderSurface(
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        reqBitrate: Int,
        iFrameSec: Int,
        cbr: Boolean,
        maxSpeed: Boolean
    ): Pair<OpenedCodec, Surface>? {
        val bitrate = if (reqBitrate > 0) reqBitrate.coerceIn(250_000, 120_000_000)
        else ((width.toLong() * height.toLong() * fps.toLong()) / 5L).toInt().coerceIn(2_000_000, 40_000_000)
        val iFrame = if (iFrameSec > 0) iFrameSec else 2

        val ranked = rankedCodecsFor(mime, isEncoder = true, width = width, height = height, preferLowLatency = false)
        for (entry in ranked) {
            var enc: MediaCodec? = null
            var surf: Surface? = null
            val ok = runCatching {
                val codec = MediaCodec.createByCodecName(entry.name)
                enc = codec
                val fmt = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrame)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    )
                    if (maxSpeed) setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                }
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val inputSurface = codec.createInputSurface()
                surf = inputSurface
                Pair(
                    OpenedCodec(codec, entry.name, entry.isHardware, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface),
                    inputSurface
                )
            }.getOrNull()
            if (ok != null) return ok
            runCatching { surf?.release() }
            runCatching { enc?.release() }
        }
        return null
    }

    private fun openVideoEncoder(
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        reqBitrate: Int,
        iFrameSec: Int,
        cbr: Boolean,
        maxSpeed: Boolean
    ): OpenedCodec? {
        val bitrate = if (reqBitrate > 0) reqBitrate.coerceIn(250_000, 120_000_000)
        else ((width.toLong() * height.toLong() * fps.toLong()) / 5L).toInt().coerceIn(2_000_000, 40_000_000)
        val iFrame = if (iFrameSec > 0) iFrameSec else 2

        val ranked = rankedCodecsFor(mime, isEncoder = true, width = width, height = height, preferLowLatency = false)
        // Prefer direct linear NV12 SemiPlanar first (single bulk memcpy on Qualcomm c2.qti.* HW encoders!)
        val preferredColorFormats = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        )

        for (entry in ranked) {
            for (cf in preferredColorFormats) {
                var enc: MediaCodec? = null
                val ok = runCatching {
                    val codec = MediaCodec.createByCodecName(entry.name)
                    enc = codec
                    val fmt = MediaFormat.createVideoFormat(mime, width, height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, cf)
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrame)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                            else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        )
                        if (maxSpeed) setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    }
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    OpenedCodec(codec, entry.name, entry.isHardware, cf)
                }.getOrNull()
                if (ok != null) return ok
                runCatching { enc?.release() }
            }
        }
        return null
    }

    private fun queryEncoderInputLayout(codec: MediaCodec, width: Int, height: Int): Pair<Int, Int> {
        val inFmt = runCatching { codec.inputFormat }.getOrNull()
        val stride = if (inFmt != null && inFmt.containsKey(MediaFormat.KEY_STRIDE)) {
            inFmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(width)
        } else width
        val slice = if (inFmt != null && inFmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) {
            inFmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(height)
        } else height
        return Pair(stride, slice)
    }

    private fun openAudioDecoder(mime: String, sampleRate: Int, channels: Int, csd: ByteArray?): OpenedCodec? {
        val ranked = rankedCodecsFor(mime, isEncoder = false, width = 0, height = 0, preferLowLatency = true)
        for (entry in ranked) {
            var dec: MediaCodec? = null
            val ok = runCatching {
                dec = MediaCodec.createByCodecName(entry.name)
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                    if (csd != null && csd.isNotEmpty()) setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                }
                dec!!.configure(fmt, null, null, 0)
                OpenedCodec(dec!!, entry.name, entry.isHardware, 0)
            }.getOrNull()
            if (ok != null) return ok
            runCatching { dec?.release() }
        }
        return null
    }

    private fun openAudioEncoder(mime: String, sampleRate: Int, channels: Int, reqBitrate: Int): OpenedCodec? {
        val bitrate = if (reqBitrate > 0) reqBitrate.coerceIn(16_000, 1_536_000) else 192_000
        val ranked = rankedCodecsFor(mime, isEncoder = true, width = 0, height = 0, preferLowLatency = false)
        for (entry in ranked) {
            var enc: MediaCodec? = null
            val ok = runCatching {
                enc = MediaCodec.createByCodecName(entry.name)
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    if (mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true)) {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    }
                }
                enc!!.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                OpenedCodec(enc!!, entry.name, entry.isHardware, 0)
            }.getOrNull()
            if (ok != null) return ok
            runCatching { enc?.release() }
        }
        return null
    }

    // ==================== CROP-AWARE YUV PLANE EXTRACTION & FEEDING ====================

    private data class ParsedVideoFormat(
        val width: Int,
        val height: Int,
        val stride: Int,
        val sliceHeight: Int,
        val cropLeft: Int,
        val cropTop: Int
    )

    private fun parseOutputVideoFormat(fmt: MediaFormat, fallbackW: Int, fallbackH: Int): ParsedVideoFormat {
        val rawW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else fallbackW
        val rawH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else fallbackH
        val cropL = if (fmt.containsKey("crop-left")) fmt.getInteger("crop-left") else 0
        val cropT = if (fmt.containsKey("crop-top")) fmt.getInteger("crop-top") else 0
        val cropR = if (fmt.containsKey("crop-right")) fmt.getInteger("crop-right") else (rawW - 1)
        val cropB = if (fmt.containsKey("crop-bottom")) fmt.getInteger("crop-bottom") else (rawH - 1)
        val w = (cropR - cropL + 1).coerceIn(2, rawW)
        val h = (cropB - cropT + 1).coerceIn(2, rawH)
        val stride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) fmt.getInteger(MediaFormat.KEY_STRIDE) else rawW
        val slice = if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else rawH
        return ParsedVideoFormat(w, h, stride.coerceAtLeast(rawW), slice.coerceAtLeast(rawH), cropL, cropT)
    }

    private fun extractDecodedFrameToDirect(
        codec: MediaCodec,
        outIndex: Int,
        info: MediaCodec.BufferInfo,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        dstDirect: ByteBuffer,
        dstOffset: Int,
        maxBytes: Int,
        wantI420: Boolean
    ): Int {
        val needed = (width * height * 3) / 2
        if (needed > maxBytes) return 0

        // Fast path: Android Image API handles Qualcomm/Mali/Exynos vendor strides, pixelStride & crop rects automatically
        val img: Image? = runCatching { codec.getOutputImage(outIndex) }.getOrNull()
        if (img != null) {
            try {
                val planes = img.planes
                if (planes.size >= 3) {
                    val crop: Rect = img.cropRect
                    val cw = crop.width().coerceAtMost(width)
                    val ch = crop.height().coerceAtMost(height)
                    val dst = dstDirect.duplicate()
                    dst.position(dstOffset)
                    copyImageYuv420ToDirect(planes, crop.left, crop.top, cw, ch, dst, wantI420)
                    return (cw * ch * 3) / 2
                }
            } finally {
                img.close()
            }
        }

        val outBuf = codec.getOutputBuffer(outIndex) ?: return 0
        val dst = dstDirect.duplicate()
        dst.position(dstOffset)
        copyLinearNv12BufferToDirect(outBuf, info.offset, width, height, stride, sliceHeight, cropLeft, cropTop, dst, wantI420)
        return needed
    }

    private fun extractDecodedFrameToArray(
        codec: MediaCodec,
        outIndex: Int,
        info: MediaCodec.BufferInfo,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        dstArr: ByteArray,
        wantI420: Boolean
    ): Int {
        val wrap = ByteBuffer.wrap(dstArr)
        return extractDecodedFrameToDirect(
            codec, outIndex, info, width, height, stride, sliceHeight,
            cropLeft, cropTop, wrap, 0, dstArr.size, wantI420
        )
    }

    private fun copyImageYuv420ToDirect(
        planes: Array<Image.Plane>,
        cropLeft: Int,
        cropTop: Int,
        width: Int,
        height: Int,
        dst: ByteBuffer,
        wantI420: Boolean
    ) {
        // Plane 0: Y
        val yBuf = planes[0].buffer.duplicate()
        val yRowStride = planes[0].rowStride
        val yPixStride = planes[0].pixelStride
        if (yPixStride == 1) {
            if (cropLeft == 0 && yRowStride == width && (cropTop * yRowStride + width * height) <= yBuf.limit()) {
                val off = cropTop * yRowStride
                yBuf.position(off)
                yBuf.limit(off + width * height)
                dst.put(yBuf)
                yBuf.limit(yBuf.capacity())
            } else {
                for (row in 0 until height) {
                    val off = (cropTop + row) * yRowStride + cropLeft
                    if (off + width > yBuf.limit()) break
                    yBuf.position(off)
                    yBuf.limit(off + width)
                    dst.put(yBuf)
                    yBuf.limit(yBuf.capacity())
                }
            }
        } else {
            for (row in 0 until height) {
                val rowBase = (cropTop + row) * yRowStride + cropLeft * yPixStride
                for (col in 0 until width) {
                    dst.put(yBuf.get(rowBase + col * yPixStride))
                }
            }
        }

        // Planes 1 & 2: U and V
        val uBuf = planes[1].buffer.duplicate()
        val vBuf = planes[2].buffer.duplicate()
        val uRowStride = planes[1].rowStride
        val vRowStride = planes[2].rowStride
        val uPixStride = planes[1].pixelStride
        val vPixStride = planes[2].pixelStride
        val uvW = width / 2
        val uvH = height / 2
        val uvCropL = cropLeft / 2
        val uvCropT = cropTop / 2

        if (!wantI420) {
            // Output NV12 (interleaved UV) via single bulk put() per row (avoids 1M+ per-byte JNI calls)
            val uRowTmp = ByteArray(uRowStride.coerceAtLeast(width))
            val vRowTmp = ByteArray(vRowStride.coerceAtLeast(width))
            val uvOutRow = ByteArray(width)
            for (row in 0 until uvH) {
                val uOff = (uvCropT + row) * uRowStride + uvCropL * uPixStride
                val vOff = (uvCropT + row) * vRowStride + uvCropL * vPixStride
                val uSpan = ((uvW - 1) * uPixStride + 1).coerceAtLeast(0)
                val vSpan = ((uvW - 1) * vPixStride + 1).coerceAtLeast(0)
                if (uOff + uSpan > uBuf.limit() || vOff + vSpan > vBuf.limit()) break
                uBuf.position(uOff); uBuf.get(uRowTmp, 0, uSpan)
                vBuf.position(vOff); vBuf.get(vRowTmp, 0, vSpan)
                for (col in 0 until uvW) {
                    uvOutRow[col * 2] = uRowTmp[col * uPixStride]
                    uvOutRow[col * 2 + 1] = vRowTmp[col * vPixStride]
                }
                dst.put(uvOutRow, 0, uvW * 2)
            }
        } else {
            // Output I420 (planar Y, then U, then V)
            if (uPixStride == 1 && vPixStride == 1) {
                for (row in 0 until uvH) {
                    val off = (uvCropT + row) * uRowStride + uvCropL
                    uBuf.position(off); uBuf.limit(off + uvW); dst.put(uBuf); uBuf.limit(uBuf.capacity())
                }
                for (row in 0 until uvH) {
                    val off = (uvCropT + row) * vRowStride + uvCropL
                    vBuf.position(off); vBuf.limit(off + uvW); dst.put(vBuf); vBuf.limit(vBuf.capacity())
                }
            } else {
                val rowTmp = ByteArray(maxOf(uRowStride, vRowStride).coerceAtLeast(width))
                val outRow = ByteArray(uvW)
                for (row in 0 until uvH) {
                    val uOff = (uvCropT + row) * uRowStride + uvCropL * uPixStride
                    val span = ((uvW - 1) * uPixStride + 1).coerceAtLeast(0)
                    if (uOff + span > uBuf.limit()) break
                    uBuf.position(uOff); uBuf.get(rowTmp, 0, span)
                    for (col in 0 until uvW) outRow[col] = rowTmp[col * uPixStride]
                    dst.put(outRow, 0, uvW)
                }
                for (row in 0 until uvH) {
                    val vOff = (uvCropT + row) * vRowStride + uvCropL * vPixStride
                    val span = ((uvW - 1) * vPixStride + 1).coerceAtLeast(0)
                    if (vOff + span > vBuf.limit()) break
                    vBuf.position(vOff); vBuf.get(rowTmp, 0, span)
                    for (col in 0 until uvW) outRow[col] = rowTmp[col * vPixStride]
                    dst.put(outRow, 0, uvW)
                }
            }
        }
    }

    private fun copyLinearNv12BufferToDirect(
        src: ByteBuffer,
        offset: Int,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        dst: ByteBuffer,
        wantI420: Boolean
    ) {
        val dup = src.duplicate()
        val effStride = stride.coerceAtLeast(width)
        val effSlice = sliceHeight.coerceAtLeast(height)
        val uvH = height / 2
        val uvW = width / 2

        for (row in 0 until height) {
            val sPos = offset + (cropTop + row) * effStride + cropLeft
            if (sPos + width > dup.limit()) break
            dup.position(sPos)
            dup.limit(sPos + width)
            dst.put(dup)
            dup.limit(dup.capacity())
        }

        val uvBase = offset + effStride * effSlice
        if (!wantI420) {
            for (row in 0 until uvH) {
                val sPos = uvBase + (cropTop / 2 + row) * effStride + (cropLeft and 0x7FFFFFFE)
                if (sPos + width > dup.limit()) break
                dup.position(sPos)
                dup.limit(sPos + width)
                dst.put(dup)
                dup.limit(dup.capacity())
            }
        } else {
            // De-interleave NV12 UV -> planar U then V
            for (row in 0 until uvH) {
                val sPos = uvBase + (cropTop / 2 + row) * effStride + (cropLeft and 0x7FFFFFFE)
                if (sPos + width > dup.limit()) break
                for (col in 0 until uvW) dst.put(dup.get(sPos + col * 2))
            }
            for (row in 0 until uvH) {
                val sPos = uvBase + (cropTop / 2 + row) * effStride + (cropLeft and 0x7FFFFFFE)
                if (sPos + width > dup.limit()) break
                for (col in 0 until uvW) dst.put(dup.get(sPos + col * 2 + 1))
            }
        }
    }

    private fun writeRawVideoFrameToEncoder(
        codec: MediaCodec,
        inIndex: Int,
        encoderColorFormat: Int,
        srcBuf: ByteBuffer,
        srcLen: Int,
        width: Int,
        height: Int,
        srcIsI420: Boolean,
        encStride: Int = width,
        encSliceHeight: Int = height
    ): Int {
        val expected = (width * height * 3) / 2
        if (srcLen < expected) return 0

        // Prefer Image API when encoder is configured with COLOR_FormatYUV420Flexible (handles vendor strides cleanly!)
        if (encoderColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
            val img: Image? = runCatching { codec.getInputImage(inIndex) }.getOrNull()
            if (img != null) {
                try {
                    val planes = img.planes
                    if (planes.size >= 3) {
                        val s = srcBuf.duplicate()
                        val sBase = s.position()
                        val ySize = width * height
                        val uvW = width / 2
                        val uvH = height / 2

                        // Y plane
                        val yDst = planes[0].buffer
                        val yRowStride = planes[0].rowStride
                        if (yRowStride == width && yDst.capacity() >= ySize) {
                            s.position(sBase)
                            s.limit(sBase + ySize)
                            yDst.position(0)
                            yDst.put(s)
                            s.limit(s.capacity())
                        } else {
                            for (row in 0 until height) {
                                s.position(sBase + row * width)
                                s.limit(sBase + row * width + width)
                                yDst.position(row * yRowStride)
                                yDst.put(s)
                                s.limit(s.capacity())
                            }
                        }

                        // U and V planes
                        val uDst = planes[1].buffer
                        val vDst = planes[2].buffer
                        val uRowStride = planes[1].rowStride
                        val vRowStride = planes[2].rowStride
                        val uPixStride = planes[1].pixelStride
                        val vPixStride = planes[2].pixelStride

                        if (uPixStride == 1 && vPixStride == 1) {
                            // Planar destination (I420 / YV12): bulk row copies (zero per-byte JNI)
                            if (srcIsI420) {
                                val uOff = sBase + ySize
                                val vOff = uOff + uvW * uvH
                                for (row in 0 until uvH) {
                                    s.position(uOff + row * uvW)
                                    s.limit(uOff + row * uvW + uvW)
                                    uDst.position(row * uRowStride)
                                    uDst.put(s)
                                    s.limit(s.capacity())

                                    s.position(vOff + row * uvW)
                                    s.limit(vOff + row * uvW + uvW)
                                    vDst.position(row * vRowStride)
                                    vDst.put(s)
                                    s.limit(s.capacity())
                                }
                            } else {
                                val uvOff = sBase + ySize
                                val srcRow = ByteArray(width)
                                val uRow = ByteArray(uvW)
                                val vRow = ByteArray(uvW)
                                for (row in 0 until uvH) {
                                    s.position(uvOff + row * width)
                                    s.get(srcRow, 0, width)
                                    for (col in 0 until uvW) {
                                        uRow[col] = srcRow[col * 2]
                                        vRow[col] = srcRow[col * 2 + 1]
                                    }
                                    uDst.position(row * uRowStride)
                                    uDst.put(uRow, 0, uvW)
                                    vDst.position(row * vRowStride)
                                    vDst.put(vRow, 0, uvW)
                                }
                            }
                        } else if (srcIsI420) {
                            val uOff = sBase + ySize
                            val vOff = uOff + uvW * uvH
                            val uRow = ByteArray(uvW)
                            val vRow = ByteArray(uvW)
                            for (row in 0 until uvH) {
                                s.position(uOff + row * uvW); s.get(uRow, 0, uvW)
                                s.position(vOff + row * uvW); s.get(vRow, 0, uvW)
                                val uRowDst = row * uRowStride
                                val vRowDst = row * vRowStride
                                for (col in 0 until uvW) {
                                    uDst.put(uRowDst + col * uPixStride, uRow[col])
                                    vDst.put(vRowDst + col * vPixStride, vRow[col])
                                }
                            }
                        } else {
                            // Source is NV12 (interleaved UV)
                            val uvOff = sBase + ySize
                            val srcRow = ByteArray(width)
                            for (row in 0 until uvH) {
                                s.position(uvOff + row * width)
                                s.get(srcRow, 0, width)
                                val uRowDst = row * uRowStride
                                val vRowDst = row * vRowStride
                                for (col in 0 until uvW) {
                                    uDst.put(uRowDst + col * uPixStride, srcRow[col * 2])
                                    vDst.put(vRowDst + col * vPixStride, srcRow[col * 2 + 1])
                                }
                            }
                        }
                        return expected
                    }
                } finally {
                    img.close()
                }
            }
        }

        // Direct ByteBuffer fast path for explicit SemiPlanar (NV12) / Planar (I420) encoders
        val dst = codec.getInputBuffer(inIndex) ?: return 0
        dst.clear()
        val s = srcBuf.duplicate()
        val sBase = s.position()
        val ySize = width * height
        val uvW = width / 2
        val uvH = height / 2
        val wantPlanar = (encoderColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)

        var effStride = encStride.coerceAtLeast(width)
        var effSlice = encSliceHeight.coerceAtLeast(height)
        val paddedTotal = if (!wantPlanar) {
            effStride * effSlice + effStride * uvH
        } else {
            val uvStride = effStride / 2
            effStride * effSlice + uvStride * (effSlice / 2) + uvStride * uvH
        }
        if (paddedTotal > dst.capacity()) {
            effStride = width
            effSlice = height
        }

        if (srcIsI420 == wantPlanar && effStride == width && effSlice == height) {
            val copyLen = minOf(expected, dst.capacity())
            s.limit(sBase + copyLen)
            dst.put(s)
            return copyLen
        }

        // Copy Y plane (packed or stride-padded)
        if (effStride == width) {
            s.position(sBase)
            s.limit(sBase + ySize)
            dst.put(s)
            s.limit(s.capacity())
        } else {
            for (row in 0 until height) {
                s.position(sBase + row * width)
                s.limit(sBase + row * width + width)
                dst.position(row * effStride)
                dst.put(s)
                s.limit(s.capacity())
            }
        }

        val uvDstBase = effStride * effSlice
        if (!wantPlanar) {
            if (!srcIsI420) {
                val uvSrcBase = sBase + ySize
                if (effStride == width) {
                    dst.position(uvDstBase)
                    s.position(uvSrcBase)
                    s.limit(uvSrcBase + width * uvH)
                    dst.put(s)
                    s.limit(s.capacity())
                } else {
                    for (row in 0 until uvH) {
                        s.position(uvSrcBase + row * width)
                        s.limit(uvSrcBase + row * width + width)
                        dst.position(uvDstBase + row * effStride)
                        dst.put(s)
                        s.limit(s.capacity())
                    }
                }
            } else {
                // I420 -> NV12 via row-level bulk ByteArray (zero per-byte JNI)
                val uOff = sBase + ySize
                val vOff = uOff + uvW * uvH
                val uRow = ByteArray(uvW)
                val vRow = ByteArray(uvW)
                val uvRow = ByteArray(width)
                for (row in 0 until uvH) {
                    s.position(uOff + row * uvW); s.get(uRow, 0, uvW)
                    s.position(vOff + row * uvW); s.get(vRow, 0, uvW)
                    for (col in 0 until uvW) {
                        uvRow[col * 2] = uRow[col]
                        uvRow[col * 2 + 1] = vRow[col]
                    }
                    dst.position(uvDstBase + row * effStride)
                    dst.put(uvRow, 0, width)
                }
            }
            return minOf(uvDstBase + effStride * uvH, dst.capacity())
        } else {
            val uvStride = effStride / 2
            val vDstBase = uvDstBase + uvStride * (effSlice / 2)
            if (srcIsI420) {
                val uOff = sBase + ySize
                val vOff = uOff + uvW * uvH
                for (row in 0 until uvH) {
                    s.position(uOff + row * uvW); s.limit(uOff + row * uvW + uvW)
                    dst.position(uvDstBase + row * uvStride); dst.put(s)
                    s.limit(s.capacity())

                    s.position(vOff + row * uvW); s.limit(vOff + row * uvW + uvW)
                    dst.position(vDstBase + row * uvStride); dst.put(s)
                    s.limit(s.capacity())
                }
            } else {
                // NV12 -> I420 via row-level bulk ByteArray (zero per-byte JNI)
                val uvOff = sBase + ySize
                val srcRow = ByteArray(width)
                val uRow = ByteArray(uvW)
                val vRow = ByteArray(uvW)
                for (row in 0 until uvH) {
                    s.position(uvOff + row * width); s.get(srcRow, 0, width)
                    for (col in 0 until uvW) {
                        uRow[col] = srcRow[col * 2]
                        vRow[col] = srcRow[col * 2 + 1]
                    }
                    dst.position(uvDstBase + row * uvStride); dst.put(uRow, 0, uvW)
                    dst.position(vDstBase + row * uvStride); dst.put(vRow, 0, uvW)
                }
            }
            return minOf(vDstBase + uvStride * uvH, dst.capacity())
        }
    }

    private fun scaleNv12Nearest(
        src: ByteArray, srcW: Int, srcH: Int,
        dst: ByteArray, dstW: Int, dstH: Int,
        xLut: IntArray, uvXLut: IntArray
    ) {
        val srcY = srcW * srcH
        val dstY = dstW * dstH
        for (y in 0 until dstH) {
            val sRow = ((y * srcH) / dstH) * srcW
            val dRow = y * dstW
            for (x in 0 until dstW) {
                dst[dRow + x] = src[sRow + xLut[x]]
            }
        }
        val dUvH = dstH / 2
        val dUvW = dstW / 2
        val sUvH = srcH / 2
        for (y in 0 until dUvH) {
            val sRow = srcY + ((y * sUvH) / dUvH) * srcW
            val dRow = dstY + y * dstW
            for (x in 0 until dUvW) {
                val sOff = sRow + uvXLut[x]
                val dOff = dRow + (x shl 1)
                dst[dOff] = src[sOff]
                dst[dOff + 1] = src[sOff + 1]
            }
        }
    }

    // ==================== SMART H.264 / HEVC CODEC-CONFIG (SPS/PPS/VPS) DETECTOR ====================

    private fun isPureCodecConfigPacket(mime: String, data: ByteArray, len: Int): Boolean {
        val isAvc = mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
        val isHevc = mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
        if ((!isAvc && !isHevc) || len < 5) return false

        var foundNal = false
        var i = 0
        while (i + 3 < len) {
            val scLen = when {
                data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 -> 3
                i + 4 < len && data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> 4
                else -> 0
            }
            if (scLen > 0) {
                val hdrIdx = i + scLen
                if (hdrIdx < len) {
                    foundNal = true
                    val b = data[hdrIdx].toInt() and 0xFF
                    if (isAvc) {
                        val nalType = b and 0x1F
                        if (nalType != 7 && nalType != 8 && nalType != 9) return false
                    } else {
                        val nalType = (b ushr 1) and 0x3F
                        if (nalType != 32 && nalType != 33 && nalType != 34 && nalType != 35) return false
                    }
                    i = hdrIdx + 1
                    continue
                }
            }
            i++
        }
        return foundNal
    }

    private fun writeV4OpenResp(
        output: DataOutputStream,
        status: Int,
        inSlots: Int,
        outSlots: Int,
        inSlotBytes: Int,
        outSlotBytes: Int,
        inBaseOffset: Int,
        outBaseOffset: Int,
        isHardware: Boolean,
        actualWidth: Int,
        actualHeight: Int,
        ringName: String,
        codecName: String
    ) {
        val ringBytes = ringName.toByteArray(Charsets.UTF_8)
        val codecBytes = codecName.toByteArray(Charsets.UTF_8)
        val raw = ByteArray(56)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 0x34415645) // ASCII "EVA4" in LE
        bb.putInt(4, status)
        bb.putInt(8, inSlots)
        bb.putInt(12, outSlots)
        bb.putInt(16, inSlotBytes)
        bb.putInt(20, outSlotBytes)
        bb.putInt(24, inBaseOffset)
        bb.putInt(28, outBaseOffset)
        bb.putInt(32, if (isHardware) 1 else 0)
        bb.putInt(36, actualWidth)
        bb.putInt(40, actualHeight)
        bb.putInt(44, ringBytes.size)
        bb.putInt(48, codecBytes.size)
        bb.putInt(52, 0)
        output.write(raw)
        if (ringBytes.isNotEmpty()) output.write(ringBytes)
        if (codecBytes.isNotEmpty()) output.write(codecBytes)
        output.flush()
    }

    private fun align4K(v: Int): Int = (v + 4095) and 4095.inv()

    private fun mapCodecMime(codecId: Int): String? = when (codecId) {
        // Video codecs
        CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
        CODEC_VP9 -> MediaFormat.MIMETYPE_VIDEO_VP9
        CODEC_AV1 -> MediaFormat.MIMETYPE_VIDEO_AV1
        CODEC_VP8 -> MediaFormat.MIMETYPE_VIDEO_VP8
        CODEC_MPEG4 -> MediaFormat.MIMETYPE_VIDEO_MPEG4
        CODEC_MPEG2 -> MediaFormat.MIMETYPE_VIDEO_MPEG2
        CODEC_H263 -> MediaFormat.MIMETYPE_VIDEO_H263
        CODEC_DOLBY_VISION -> MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
        // Audio codecs
        CODEC_AAC -> MediaFormat.MIMETYPE_AUDIO_AAC
        CODEC_OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
        CODEC_FLAC -> MediaFormat.MIMETYPE_AUDIO_FLAC
        CODEC_MP3 -> MediaFormat.MIMETYPE_AUDIO_MPEG
        CODEC_VORBIS -> MediaFormat.MIMETYPE_AUDIO_VORBIS
        CODEC_AMR_NB -> MediaFormat.MIMETYPE_AUDIO_AMR_NB
        CODEC_AMR_WB -> MediaFormat.MIMETYPE_AUDIO_AMR_WB
        CODEC_AC3 -> MediaFormat.MIMETYPE_AUDIO_AC3
        CODEC_EAC3 -> MediaFormat.MIMETYPE_AUDIO_EAC3
        else -> null
    }

    private fun normalizeMimeAlias(raw: String): String? {
        val s = raw.trim().lowercase()
        if (s.isEmpty()) return null
        if (s.contains('/')) return s
        return when (s) {
            "h264", "avc", "x264", "avc1" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "h265", "hevc", "x265", "hvc1", "hev1" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            "vp9" -> MediaFormat.MIMETYPE_VIDEO_VP9
            "av1", "av01" -> MediaFormat.MIMETYPE_VIDEO_AV1
            "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
            "mpeg4", "mp4v", "xvid", "divx" -> MediaFormat.MIMETYPE_VIDEO_MPEG4
            "mpeg2", "mp2v" -> MediaFormat.MIMETYPE_VIDEO_MPEG2
            "h263", "3gp" -> MediaFormat.MIMETYPE_VIDEO_H263
            "dv", "dolbyvision", "dolby-vision" -> MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
            "aac", "mp4a", "m4a" -> MediaFormat.MIMETYPE_AUDIO_AAC
            "opus" -> MediaFormat.MIMETYPE_AUDIO_OPUS
            "flac" -> MediaFormat.MIMETYPE_AUDIO_FLAC
            "mp3", "mpeg" -> MediaFormat.MIMETYPE_AUDIO_MPEG
            "vorbis", "ogg" -> MediaFormat.MIMETYPE_AUDIO_VORBIS
            "amr", "amrnb", "amr-nb" -> MediaFormat.MIMETYPE_AUDIO_AMR_NB
            "amrwb", "amr-wb" -> MediaFormat.MIMETYPE_AUDIO_AMR_WB
            "ac3", "ac-3" -> MediaFormat.MIMETYPE_AUDIO_AC3
            "eac3", "e-ac-3", "ec3" -> MediaFormat.MIMETYPE_AUDIO_EAC3
            else -> null
        }
    }

    companion object {
        const val CAPS_FILE_NAME = "codecs.json"

        // Protocol v3 (termuxva_drv_video.so legacy compat)
        private const val HELLO_MAGIC_V3 = 0x444D4400
        private const val PROTOCOL_VERSION_V3 = 3
        private const val XFER_INLINE = 0

        // Protocol v4 ("EVA4" zero-copy SHM ring + universal codecs + native transcode)
        private const val HELLO_MAGIC_V4 = 0x45564134 // Big-endian "EVA4"
        private const val PROTOCOL_VERSION_V4 = 4
        private const val V4_IN_SLOTS = 4
        private const val V4_OUT_SLOTS = 4

        private const val MODE_DECODE = 0
        private const val MODE_ENCODE = 1
        private const val MODE_TRANSCODE = 2
        private const val MODE_CAPS = 3

        private const val STATUS_OK = 0
        private const val STATUS_UNSUPPORTED = 1
        private const val STATUS_INIT_FAIL = 2
        private const val STATUS_IO_ERR = 3

        // Open request flags
        private const val FLAG_LOW_LATENCY = 1 shl 0
        private const val FLAG_MAX_SPEED = 1 shl 1
        private const val FLAG_OUT_I420 = 1 shl 2
        private const val FLAG_IN_I420 = 1 shl 3
        private const val FLAG_CBR = 1 shl 4
        private const val FLAG_COPY_AUDIO = 1 shl 5

        // v4 per-frame commands
        private const val CMD_SUBMIT = 1
        private const val CMD_POLL_OUT = 2
        private const val CMD_FLUSH = 3
        private const val CMD_EOS = 4
        private const val CMD_RECONFIG = 5
        private const val CMD_CLOSE = 6

        private const val CMD_FLAG_CODEC_CONFIG = 1 shl 0
        private const val CMD_FLAG_KEYFRAME = 1 shl 1
        private const val CMD_FLAG_WAIT_OUTPUT = 1 shl 2
        private const val CMD_FLAG_REQUEST_IDR = 1 shl 3

        // v4 per-frame responses
        private const val V4_RESP_FRAME_READY = 0
        private const val V4_RESP_NEED_MORE = 1
        private const val V4_RESP_EOS = 2
        private const val V4_RESP_ACK = 4
        private const val V4_RESP_PROGRESS = 5
        private const val V4_RESP_ERROR = 0xFF

        private const val RESP_FLAG_CSD = 1 shl 0
        private const val RESP_FLAG_KEYFRAME = 1 shl 1
        private const val RESP_FLAG_INPUT_CONSUMED = 1 shl 3
        private const val RESP_FLAG_EOS_TRAILING = 1 shl 4

        // Video codec IDs
        private const val CODEC_H264 = 0
        private const val CODEC_HEVC = 1
        private const val CODEC_VP9 = 2
        private const val CODEC_AV1 = 3
        private const val CODEC_VP8 = 4
        private const val CODEC_MPEG4 = 5
        private const val CODEC_MPEG2 = 6
        private const val CODEC_H263 = 7
        private const val CODEC_DOLBY_VISION = 8

        // Audio codec IDs
        private const val CODEC_AAC = 16
        private const val CODEC_OPUS = 17
        private const val CODEC_FLAC = 18
        private const val CODEC_MP3 = 19
        private const val CODEC_VORBIS = 20
        private const val CODEC_AMR_NB = 21
        private const val CODEC_AMR_WB = 22
        private const val CODEC_AC3 = 23
        private const val CODEC_EAC3 = 24

        private const val CODEC_BY_MIME = 255

        private const val TIMEOUT_US = 15_000L
    }
}
