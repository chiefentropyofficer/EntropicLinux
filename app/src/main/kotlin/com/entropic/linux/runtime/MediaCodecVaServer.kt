@file:Suppress("DEPRECATION")
package com.entropic.linux.runtime

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import com.entropic.linux.EntropicContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MediaCodecVaServer(private val context: Context) {

    private val running = AtomicBoolean(false)
    private val activeSessions = AtomicInteger(0)
    private val activeClientSockets = ConcurrentHashMap.newKeySet<LocalSocket>()
    private var acceptJob: Job? = null
    private var listenerSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    @Volatile private var activeSockFile: File? = null

    fun isRunning(): Boolean = running.get()
    fun activeSessionCount(): Int = activeSessions.get()

    fun start(
        scope: CoroutineScope,
        onLog: (String) -> Unit,
        targetRuntimeDir: File = EntropicContracts.entropicRuntimeDir(context)
    ) {
        if (running.get()) stop()
        if (!running.compareAndSet(false, true)) return

        targetRuntimeDir.mkdirs()
        val sockFile = File(targetRuntimeDir, EntropicContracts.SOCKET_VAAPI)
        activeSockFile = sockFile
        if (sockFile.exists()) sockFile.delete()

        val server = runCatching {
            val raw = LocalSocket(LocalSocket.SOCKET_STREAM)
            raw.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.chmod(sockFile.absolutePath, 0x1B6)
            Os.listen(raw.fileDescriptor, 16)
            listenerSocket = raw
            LocalServerSocket(raw.fileDescriptor)
        }.getOrElse { err ->
            running.set(false)
            onLog("[VAAPI:ERR] Failed to bind ${sockFile.absolutePath}: ${err.message}")
            return
        }

        serverSocket = server
        onLog("[VAAPI] MediaCodec DMD v3 bridge listening at /tmp/entropic/${EntropicContracts.SOCKET_VAAPI}")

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
        /* R9-15: LocalServerSocket(raw.fileDescriptor) aliases listenerSocket's fd —
         * close exactly one owner (see HostRadioBridge). */
        runCatching { serverSocket?.close() }
        serverSocket = null
        listenerSocket = null
        runCatching { (activeSockFile ?: File(EntropicContracts.entropicRuntimeDir(context), EntropicContracts.SOCKET_VAAPI)).delete() }
        activeSockFile = null
    }

    private fun handleClient(client: LocalSocket, onLog: (String) -> Unit) {
        val sessionNum = activeSessions.incrementAndGet()
        var codec: MediaCodec? = null
        try {
            val input = DataInputStream(BufferedInputStream(client.inputStream, 65536))
            val output = DataOutputStream(BufferedOutputStream(client.outputStream, 65536))

            val magic = input.readInt()
            if (magic != HELLO_MAGIC) {
                onLog("[VAAPI:WARN] Session #$sessionNum invalid magic 0x${magic.toString(16)}")
                return
            }
            val version = input.readInt()
            val mode = input.readInt()
            val codecId = input.readInt()
            val width = input.readInt().coerceIn(64, 4096)
            val height = input.readInt().coerceIn(64, 2160)

            val mime = mapCodecMime(codecId)
            if (mime == null) {
                writeHandshakeReply(output, STATUS_UNSUPPORTED, XFER_INLINE, width, height)
                return
            }

            codec = if (mode == MODE_ENCODE) {
                configureEncoder(mime, width, height)
            } else {
                configureDecoder(mime, width, height)
            }

            if (codec == null) {
                writeHandshakeReply(output, STATUS_INIT_FAIL, XFER_INLINE, width, height)
                return
            }

            codec.start()
            writeHandshakeReply(output, STATUS_OK, XFER_INLINE, width, height)
            onLog("[VAAPI] Session #$sessionNum active: ${if (mode == MODE_ENCODE) "ENC" else "DEC"} $mime ${width}x${height} (v$version inline)")

            if (mode == MODE_ENCODE) {
                runEncodeLoop(codec, input, output, width, height, onLog)
            } else {
                runDecodeLoop(codec, input, output, width, height, onLog)
            }
        } catch (_: EOFException) {
            // Normal client disconnect
        } catch (err: Throwable) {
            if (running.get()) {
                onLog("[VAAPI:WARN] Session #$sessionNum ended: ${err.message}")
            }
        } finally {
            activeClientSockets.remove(client)
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { client.close() }
            activeSessions.decrementAndGet()
        }
    }

    private fun writeHandshakeReply(
        output: DataOutputStream,
        status: Int,
        actualXfer: Int,
        width: Int,
        height: Int
    ) {
        output.writeInt(HELLO_MAGIC)
        output.writeInt(PROTOCOL_VERSION)
        output.writeInt(status)
        output.writeInt(actualXfer)
        output.writeInt(width)
        output.writeInt(height)
        output.flush()
    }

    private fun configureDecoder(mime: String, width: Int, height: Int): MediaCodec? {
        var decoder: MediaCodec? = null
        return runCatching {
            val dec = MediaCodec.createDecoderByType(mime)
            decoder = dec
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            dec.configure(format, null, null, 0)
            dec
        }.getOrElse {
            runCatching { decoder?.release() }
            null
        }
    }

    private fun configureEncoder(mime: String, width: Int, height: Int): MediaCodec? {
        var encoder: MediaCodec? = null
        return runCatching {
            val enc = MediaCodec.createEncoderByType(mime)
            encoder = enc
            val bitrate = (width * height * 6).coerceIn(2_000_000, 24_000_000)
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc
        }.getOrElse {
            runCatching { encoder?.release() }
            null
        }
    }

    private fun runDecodeLoop(
        codec: MediaCodec,
        input: DataInputStream,
        output: DataOutputStream,
        reqWidth: Int,
        reqHeight: Int,
        onLog: (String) -> Unit
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        var outWidth = reqWidth
        var outHeight = reqHeight
        var outStride = reqWidth
        var outSliceHeight = reqHeight

        // Emits one output event (format change or decoded frame) without a keepalive;
        // returns true when something was written to the client.
        fun emitOutputOnce(pollUs: Long, fallbackPts: Long): Boolean {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, pollUs)
            return when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = codec.outputFormat
                    outWidth = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    outHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    outStride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) fmt.getInteger(MediaFormat.KEY_STRIDE) else outWidth
                    outSliceHeight = if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else outHeight
                    output.writeInt(0)
                    output.writeLong(fallbackPts)
                    output.flush()
                    true
                }
                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    val nv12 = if (outBuf != null && bufferInfo.size > 0) {
                        extractLinearNv12(outBuf, bufferInfo.offset, outWidth, outHeight, outStride, outSliceHeight)
                    } else {
                        ByteArray(0)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    output.writeInt(nv12.size)
                    output.writeLong(bufferInfo.presentationTimeUs)
                    if (nv12.isNotEmpty()) output.write(nv12)
                    output.flush()
                    true
                }
                else -> false
            }
        }

        // R7-5: consume one ready output WITHOUT writing a reply record — the stall-drain
        // below frees input buffers, but after the request's single reply was already
        // written the freed output must not become a second reply for the same request.
        fun consumeOutputOnce(pollUs: Long): Boolean {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, pollUs)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = codec.outputFormat
                outWidth = fmt.getInteger(MediaFormat.KEY_WIDTH)
                outHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                outStride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) fmt.getInteger(MediaFormat.KEY_STRIDE) else outWidth
                outSliceHeight = if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else outHeight
                return true
            }
            if (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, false)
                return true
            }
            return false
        }

        while (running.get()) {
            val packetLen = input.readInt()
            if (packetLen < 0) break
            // R9-16: the guest controls this length — a desynced/corrupt client could
            // demand an Int.MAX_VALUE allocation on the :session heap before any
            // validation. 32MB bounds a 4096x2160 keyframe comfortably; anything
            // larger is framing corruption, so drop the session instead of OOMing.
            if (packetLen > MAX_PACKET_BYTES) {
                android.util.Log.e("EntropicVa", "Dropping VA session: packet length $packetLen > ${MAX_PACKET_BYTES}")
                break
            }
            val ptsUs = input.readLong()
            val payload = ByteArray(packetLen)
            if (packetLen > 0) input.readFully(payload)

            var inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            var replyEmitted = false
            if (inIndex < 0) {
                // Backpressure guard: never silently drop reference frames. Draining ready output
                // frees input buffers; retry within a bounded stall window before giving up.
                // R6-13: this must cover zero-length EOS packets too — dropping EOS would
                // strand the guest waiting for end-of-stream output that never arrives.
                val stallDeadline = android.os.SystemClock.elapsedRealtime() + INPUT_STALL_LIMIT_MS
                while (inIndex < 0 && running.get() &&
                    android.os.SystemClock.elapsedRealtime() < stallDeadline
                ) {
                    // R7-5: strictly ONE reply record per request. The guest client ships in
                    // the GPU vault pack (out-of-repo, unconfirmable here), and each request's
                    // reply is exactly one record — the old loop wrote one full reply record
                    // per stall iteration for the SAME request. After the single reply is
                    // written, further drain output is consumed and dropped, not written.
                    if (!replyEmitted) {
                        replyEmitted = emitOutputOnce(TIMEOUT_US, ptsUs)
                    } else {
                        consumeOutputOnce(TIMEOUT_US)
                    }
                    inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                }
            }
            if (inIndex >= 0) {
                val inBuf = codec.getInputBuffer(inIndex)
                inBuf?.clear()
                if (packetLen > 0) inBuf?.put(payload)
                val flags = if (packetLen == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codec.queueInputBuffer(inIndex, 0, packetLen, ptsUs, flags)
            } else if (packetLen > 0) {
                onLog("[VAAPI:WARN] Decoder input stalled ${INPUT_STALL_LIMIT_MS}ms — dropping one packet (${packetLen}B)")
            } else {
                // R14 (audit M-11/KB-5): the EOS packet could not be queued within the
                // bounded stall window. A synthetic empty reply already unblocks the
                // request (below), but the codec kept its mid-stream state and the NEXT
                // session on this socket wedged against buffers that would never drain.
                // Reset the codec session so the connection can serve a fresh stream.
                runCatching { codec.flush() }
                onLog("[VAAPI:WARN] Decoder input stalled ${INPUT_STALL_LIMIT_MS}ms — EOS packet dropped; synthetic empty reply sent, codec session reset")
            }

            if (!replyEmitted) {
                if (!emitOutputOnce(TIMEOUT_US, ptsUs)) {
                    output.writeInt(0)
                    output.writeLong(ptsUs)
                    output.flush()
                }
            }
        }
    }

    private fun runEncodeLoop(
        codec: MediaCodec,
        input: DataInputStream,
        output: DataOutputStream,
        width: Int,
        height: Int,
        onLog: (String) -> Unit
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        val expectedNv12Size = (width * height * 3) / 2

        // Emits one encoded packet if ready; returns true when something was written.
        fun emitEncodedOnce(pollUs: Long): Boolean {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, pollUs)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // R6 minor: the codec advertises its real output format after the first
                // frame — a normal event, but no longer silently swallowed. The caller's
                // keepalive reply keeps the request/reply framing intact.
                onLog("[VAAPI] Encoder output format changed mid-stream (normal on first frame)")
            }
            if (outIndex >= 0) {
                val outBuf = codec.getOutputBuffer(outIndex)
                val encoded = ByteArray(bufferInfo.size)
                if (outBuf != null && bufferInfo.size > 0) {
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    outBuf.get(encoded)
                }
                codec.releaseOutputBuffer(outIndex, false)
                output.writeInt(encoded.size)
                output.writeLong(bufferInfo.presentationTimeUs)
                if (encoded.isNotEmpty()) output.write(encoded)
                output.flush()
                return true
            }
            return false
        }

        // R7-5: consume one ready encoded output WITHOUT writing a reply record (see the
        // decoder's consumeOutputOnce for the rationale — one reply per request).
        fun consumeEncodedOnce(pollUs: Long): Boolean {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, pollUs)
            if (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, false)
                return true
            }
            return false
        }

        while (running.get()) {
            val frameLen = input.readInt()
            if (frameLen < 0) break
            if (frameLen > MAX_PACKET_BYTES) { /* R9-16: same bound as the encode loop */
                android.util.Log.e("EntropicVa", "Dropping VA session: frame length $frameLen > ${MAX_PACKET_BYTES}")
                break
            }
            val ptsUs = input.readLong()
            val payload = ByteArray(frameLen)
            if (frameLen > 0) input.readFully(payload)

            var inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            var replyEmitted = false
            if (inIndex < 0) {
                // Backpressure guard: drain ready output (frees input buffers) and retry within a
                // bounded stall window instead of silently discarding whole frames. R6-13: the
                // retry must also cover zero-length EOS packets — a dropped EOS leaves the
                // guest waiting forever for the encoder's final output.
                val stallDeadline = android.os.SystemClock.elapsedRealtime() + INPUT_STALL_LIMIT_MS
                while (inIndex < 0 && running.get() &&
                    android.os.SystemClock.elapsedRealtime() < stallDeadline
                ) {
                    // R7-5: strictly ONE reply record per request (same fix as the decoder).
                    if (!replyEmitted) {
                        replyEmitted = emitEncodedOnce(TIMEOUT_US)
                    } else {
                        consumeEncodedOnce(TIMEOUT_US)
                    }
                    inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                }
            }
            if (inIndex >= 0) {
                val inBuf = codec.getInputBuffer(inIndex)
                inBuf?.clear()
                val copyLen = minOf(frameLen, expectedNv12Size, inBuf?.capacity() ?: 0)
                if (copyLen > 0) inBuf?.put(payload, 0, copyLen)
                val flags = if (frameLen == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codec.queueInputBuffer(inIndex, 0, copyLen, ptsUs, flags)
            } else if (frameLen > 0) {
                onLog("[VAAPI:WARN] Encoder input stalled ${INPUT_STALL_LIMIT_MS}ms — dropping one frame (${frameLen}B)")
            } else {
                // R14 (audit M-11/KB-5): mirror of the decoder fix — reset the encoder
                // session after a dropped EOS so the socket can serve a fresh stream.
                runCatching { codec.flush() }
                onLog("[VAAPI:WARN] Encoder input stalled ${INPUT_STALL_LIMIT_MS}ms — EOS packet dropped; synthetic reply path continues, codec session reset")
            }

            if (!replyEmitted) {
                if (!emitEncodedOnce(TIMEOUT_US)) {
                    output.writeInt(0)
                    output.writeLong(ptsUs)
                    output.flush()
                }
            }
        }
    }

    private fun extractLinearNv12(
        src: ByteBuffer,
        offset: Int,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int
    ): ByteArray {
        val effectiveStride = stride.coerceAtLeast(width)
        val effectiveSlice = sliceHeight.coerceAtLeast(height)
        val ySize = width * height
        val uvHeight = height / 2
        val dst = ByteArray(ySize + width * uvHeight)

        var dstPos = 0
        for (row in 0 until height) {
            val srcPos = offset + row * effectiveStride
            if (srcPos + width > src.limit()) break
            src.position(srcPos)
            src.get(dst, dstPos, width)
            dstPos += width
        }

        val uvBase = offset + effectiveStride * effectiveSlice
        for (row in 0 until uvHeight) {
            val srcPos = uvBase + row * effectiveStride
            if (srcPos + width > src.limit()) break
            src.position(srcPos)
            src.get(dst, dstPos, width)
            dstPos += width
        }
        return dst
    }

    private fun mapCodecMime(codecId: Int): String? = when (codecId) {
        CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
        CODEC_VP9 -> MediaFormat.MIMETYPE_VIDEO_VP9
        CODEC_AV1 -> MediaFormat.MIMETYPE_VIDEO_AV1
        else -> null
    }

    companion object {
        private const val HELLO_MAGIC = 0x444D4400
        private const val PROTOCOL_VERSION = 3
        private const val MODE_DECODE = 0
        private const val MODE_ENCODE = 1
        private const val XFER_INLINE = 0

        private const val STATUS_OK = 0
        private const val STATUS_UNSUPPORTED = 1
        private const val STATUS_INIT_FAIL = 2

        private const val CODEC_H264 = 0
        private const val CODEC_HEVC = 1
        private const val CODEC_VP9 = 2
        private const val CODEC_AV1 = 3

        private const val TIMEOUT_US = 15_000L
        private const val MAX_PACKET_BYTES = 32 * 1024 * 1024

        /** Bounded window a codec input stall is retried (while draining output) before a packet is dropped. */
        private const val INPUT_STALL_LIMIT_MS = 1_500L
    }
}
