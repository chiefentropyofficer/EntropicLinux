package com.entropic.linux.runtime

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.entropic.linux.EntropicContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AudioBridgeServer(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val supervisor: ContainerSupervisor
) {
    private val running = AtomicBoolean(false)
    private val generation = AtomicLong(0L)
    private val trackLock = Any()
    private val pipeLock = Any()
    private var readerJob: Job? = null
    private var drainThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private var wakePipeRead: FileDescriptor? = null
    private var wakePipeWrite: FileDescriptor? = null

    @Volatile private var activeRuntimeDir: File? = null

    val fifoFile: File
        get() = File(activeRuntimeDir ?: EntropicContracts.entropicRuntimeDir(context), "audio.pcm")

    fun isRunning(): Boolean = running.get()

    fun start(
        scope: CoroutineScope,
        bufferMs: Int = 50,
        onLog: (String) -> Unit,
        targetRuntimeDir: File = EntropicContracts.entropicRuntimeDir(context)
    ) {
        stop()
        activeRuntimeDir = targetRuntimeDir.apply { mkdirs() }
        val created = ensureFifo(fifoFile, onLog)
        if (!created) {
            onLog("[AUDIO:WARN] Could not create audio.pcm FIFO; Linux audio will be silent.")
            return
        }

        val sampleRate = 48_000
        val frameBytes = 4 // stereo S16_LE
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val desiredHwBytes = ((sampleRate * frameBytes.toLong() * bufferMs.coerceIn(30, 120)) / 1000L).toInt()
        val bufferBytes = (maxOf(minBuf, desiredHwBytes) + frameBytes - 1) / frameBytes * frameBytes
        // Decoupled video-master jitter ring: always at least 80..120ms so Android audio backpressure
        // never blocks the Linux ALSA FIFO writer (MLT/Kdenlive video playback stays strictly on cadence).
        val ringMs = bufferMs.coerceIn(80, 120)
        val desiredRingBytes = ((sampleRate * frameBytes.toLong() * ringMs) / 1000L).toInt()
        val ringCap = (maxOf(bufferBytes * 2, desiredRingBytes) + frameBytes - 1) / frameBytes * frameBytes

        val track = createAudioTrack(sampleRate, bufferBytes, onLog) ?: return

        val pipeFds = runCatching { Os.pipe() }.getOrNull()
        val myGen = generation.incrementAndGet()
        synchronized(trackLock) { audioTrack = track }
        synchronized(pipeLock) {
            wakePipeRead = pipeFds?.getOrNull(0)
            wakePipeWrite = pipeFds?.getOrNull(1)
        }
        val ring = PcmRingBuffer(ringCap, frameBytes)
        running.set(true)
        val targetPath = fifoFile.absolutePath
        onLog("[AUDIO] Listening on ${fifoFile.name} (48kHz stereo S16_LE, hw=${bufferBytes}B, ring=${ringMs}ms/${ringCap}B, non-blocking video-master)")

        val drain = Thread({
            val outBuf = ByteArray(4096)
            var playing = false
            var consecutiveRebuilds = 0
            var idleSinceNs = 0L
            try {
                while (running.get() && generation.get() == myGen) {
                    val n = ring.pop(outBuf, 0, outBuf.size, 40L, running, generation, myGen)
                    if (!running.get() || generation.get() != myGen) break
                    if (n <= 0) {
                        val now = System.nanoTime()
                        if (playing) {
                            if (idleSinceNs == 0L) idleSinceNs = now
                            if (now - idleSinceNs >= 500_000_000L) {
                                synchronized(trackLock) {
                                    if (generation.get() == myGen) {
                                        runCatching { audioTrack?.pause(); audioTrack?.flush() }
                                    }
                                }
                                playing = false
                                idleSinceNs = 0L
                            }
                        }
                        continue
                    }
                    idleSinceNs = 0L
                    var activeTrack = synchronized(trackLock) {
                        val t = audioTrack
                        if (t == null || !running.get() || generation.get() != myGen) {
                            null
                        } else {
                            if (!playing) {
                                runCatching { t.play() }
                                playing = true
                            }
                            t
                        }
                    } ?: break

                    var off = 0
                    var zeroSpins = 0
                    while (off < n && running.get() && generation.get() == myGen) {
                        val written = runCatching {
                            activeTrack.write(outBuf, off, n - off, AudioTrack.WRITE_NON_BLOCKING)
                        }.getOrDefault(AudioTrack.ERROR_DEAD_OBJECT)
                        if (written > 0) {
                            off += written
                            zeroSpins = 0
                            consecutiveRebuilds = 0
                            continue
                        }
                        if (written == 0) {
                            zeroSpins++
                            // If AudioTrack buffer stays full for too long (>~40ms), drop this slice so
                            // the drain thread keeps tracking live video-master audio rather than building lag.
                            if (zeroSpins >= 16) {
                                ring.recordDrop((n - off).toLong(), onLog)
                                break
                            }
                            try {
                                Thread.sleep(2L)
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                            continue
                        }
                        if (written == AudioTrack.ERROR_DEAD_OBJECT || written == AudioTrack.ERROR_INVALID_OPERATION) {
                            if (consecutiveRebuilds >= MAX_ROUTE_REBUILDS) {
                                onLog("[AUDIO:WARN] AudioTrack disconnected (err=$written); dropping slice after $MAX_ROUTE_REBUILDS consecutive rebuild failures.")
                                ring.recordDrop((n - off).toLong(), onLog)
                                break
                            }
                            consecutiveRebuilds++
                            onLog("[AUDIO:ROUTE] AudioTrack disconnected (err=$written); rebuilding AAudio stream (attempt $consecutiveRebuilds/$MAX_ROUTE_REBUILDS)...")
                            val rebuilt = synchronized(trackLock) {
                                if (!running.get() || generation.get() != myGen) {
                                    null
                                } else {
                                    releaseTrackSafely(audioTrack)
                                    audioTrack = null
                                    val nt = createAudioTrack(sampleRate, bufferBytes, onLog)
                                    if (nt != null) {
                                        runCatching { nt.play() }
                                        audioTrack = nt
                                        playing = true
                                    } else {
                                        playing = false
                                    }
                                    nt
                                }
                            }
                            if (rebuilt != null) {
                                activeTrack = rebuilt
                                continue
                            }
                            try {
                                Thread.sleep(100L)
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                            break
                        }
                        break
                    }
                }
            } finally {
                synchronized(trackLock) {
                    if (generation.get() == myGen) {
                        runCatching { audioTrack?.pause(); audioTrack?.flush() }
                    }
                }
            }
        }, "entropic-audio-drain").apply {
            isDaemon = true
            start()
        }
        drainThread = drain

        readerJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(4096)
            var fd: FileDescriptor? = null
            val wakeR = pipeFds?.getOrNull(0)
            try {
                // O_RDWR | O_NONBLOCK opens FIFO immediately without blocking and avoids EOF spin when idle
                fd = Os.open(targetPath, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
                val pfds = if (wakeR != null) {
                    arrayOf(
                        StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() },
                        StructPollfd().apply { this.fd = wakeR; events = OsConstants.POLLIN.toShort() }
                    )
                } else {
                    arrayOf(
                        StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
                    )
                }
                while (isActive && running.get() && generation.get() == myGen) {
                    pfds.forEach { it.revents = 0 }
                    val ready = try {
                        Os.poll(pfds, 250)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR) continue else break
                    }
                    if (!running.get() || generation.get() != myGen) break
                    if (pfds.size > 1 && (pfds[1].revents.toInt() and (OsConstants.POLLIN or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0) {
                        break
                    }
                    if (ready <= 0) continue
                    if ((pfds[0].revents.toInt() and OsConstants.POLLIN) != 0) {
                        val n = try {
                            Os.read(fd, chunk, 0, chunk.size)
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else -1
                        }
                        if (n < 0) break
                        if (n > 0) {
                            // Never block on AudioTrack here: push straight into the bounded ring buffer.
                            ring.push(chunk, n, onLog)
                        }
                    }
                }
            } catch (err: Throwable) {
                if (running.get() && generation.get() == myGen) {
                    onLog("[AUDIO:WARN] FIFO audio loop ended: ${err.message}")
                }
            } finally {
                if (fd != null) runCatching { Os.close(fd) }
                if (wakeR != null) runCatching { Os.close(wakeR) }
                synchronized(pipeLock) {
                    if (wakePipeRead === wakeR) {
                        runCatching { wakePipeWrite?.let { Os.close(it) } }
                        wakePipeRead = null
                        wakePipeWrite = null
                    }
                }
                ring.wakeAll()
            }
        }
    }

    private fun createAudioTrack(sampleRate: Int, bufferBytes: Int, onLog: (String) -> Unit): AudioTrack? =
        runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrElse { err ->
            onLog("[AUDIO:ERR] AudioTrack init failed: ${err.message}")
            null
        }

    private fun releaseTrackSafely(track: AudioTrack?) {
        if (track == null) return
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    fun stop() {
        running.set(false)
        generation.incrementAndGet()
        synchronized(pipeLock) {
            wakePipeWrite?.let { wfd ->
                runCatching { Os.write(wfd, byteArrayOf(1), 0, 1) }
                runCatching { Os.close(wfd) }
            }
            wakePipeWrite = null
        }
        readerJob?.cancel()
        readerJob = null
        drainThread?.let { t ->
            t.interrupt()
            runCatching { t.join(300L) }
        }
        drainThread = null
        synchronized(trackLock) {
            releaseTrackSafely(audioTrack)
            audioTrack = null
        }
    }

    private class PcmRingBuffer(capacity: Int, private val frameBytes: Int) {
        private val buf = ByteArray(capacity)
        private val lock = Object()
        private var readPos = 0
        private var writePos = 0
        private var count = 0
        private val carry = ByteArray(frameBytes)
        private var carryLen = 0
        private var overrunEvents = 0L
        private var droppedBytes = 0L

        fun push(src: ByteArray, len: Int, onLog: (String) -> Unit) {
            var srcOff = 0
            var rem = len
            var logMsg: String? = null
            synchronized(lock) {
                if (carryLen > 0) {
                    val need = frameBytes - carryLen
                    val take = minOf(need, rem)
                    System.arraycopy(src, srcOff, carry, carryLen, take)
                    carryLen += take
                    srcOff += take
                    rem -= take
                    if (carryLen == frameBytes) {
                        logMsg = pushAlignedLocked(carry, 0, frameBytes) ?: logMsg
                        carryLen = 0
                    }
                }
                val aligned = (rem / frameBytes) * frameBytes
                if (aligned > 0) {
                    logMsg = pushAlignedLocked(src, srcOff, aligned) ?: logMsg
                    srcOff += aligned
                    rem -= aligned
                }
                if (rem > 0) {
                    System.arraycopy(src, srcOff, carry, 0, rem)
                    carryLen = rem
                }
                lock.notifyAll()
            }
            logMsg?.let(onLog)
        }

        private fun pushAlignedLocked(src: ByteArray, srcOff: Int, alignedLen: Int): String? {
            var off = srcOff
            var n = alignedLen
            var msg: String? = null
            if (n > buf.size) {
                val skip = n - buf.size
                off += skip
                n = buf.size
                droppedBytes += skip.toLong()
                overrunEvents++
                if (overrunEvents == 1L || overrunEvents % 100L == 0L) {
                    msg = "[AUDIO:DROP] Ring overrun #$overrunEvents (dropped=${droppedBytes}B total; video clock preserved)."
                }
            }
            val free = buf.size - count
            if (n > free) {
                val drop = ((n - free + frameBytes - 1) / frameBytes) * frameBytes
                val actualDrop = minOf(drop, count)
                readPos = (readPos + actualDrop) % buf.size
                count -= actualDrop
                droppedBytes += actualDrop.toLong()
                overrunEvents++
                if (overrunEvents == 1L || overrunEvents % 100L == 0L) {
                    msg = "[AUDIO:DROP] Ring overrun #$overrunEvents (dropped=${droppedBytes}B total; video clock preserved)."
                }
            }
            val first = minOf(n, buf.size - writePos)
            System.arraycopy(src, off, buf, writePos, first)
            val second = n - first
            if (second > 0) {
                System.arraycopy(src, off + first, buf, 0, second)
            }
            writePos = (writePos + n) % buf.size
            count += n
            return msg
        }

        fun pop(
            dst: ByteArray,
            dstOff: Int,
            maxLen: Int,
            waitMs: Long,
            running: AtomicBoolean,
            gen: AtomicLong,
            myGen: Long
        ): Int {
            synchronized(lock) {
                if (count == 0 && running.get() && gen.get() == myGen) {
                    try {
                        lock.wait(waitMs)
                    } catch (_: InterruptedException) {
                        return 0
                    }
                }
                if (count == 0 || !running.get() || gen.get() != myGen) return 0
                val want = minOf(count, (maxLen / frameBytes) * frameBytes)
                if (want <= 0) return 0
                val first = minOf(want, buf.size - readPos)
                System.arraycopy(buf, readPos, dst, dstOff, first)
                val second = want - first
                if (second > 0) {
                    System.arraycopy(buf, 0, dst, dstOff + first, second)
                }
                readPos = (readPos + want) % buf.size
                count -= want
                return want
            }
        }

        fun recordDrop(bytes: Long, onLog: (String) -> Unit) {
            var msg: String? = null
            synchronized(lock) {
                droppedBytes += bytes
                overrunEvents++
                if (overrunEvents == 1L || overrunEvents % 100L == 0L) {
                    msg = "[AUDIO:DROP] AudioTrack stall drop #$overrunEvents (dropped=${droppedBytes}B total; video clock preserved)."
                }
            }
            msg?.let(onLog)
        }

        fun wakeAll() {
            synchronized(lock) { lock.notifyAll() }
        }
    }

    companion object {
        private const val MAX_ROUTE_REBUILDS = 5

        fun isFifo(file: File): Boolean = runCatching {
            OsConstants.S_ISFIFO(Os.lstat(file.absolutePath).st_mode)
        }.getOrDefault(false)

        fun probeMkfifoCommand(): List<String>? {
            val candidates = listOf(
                listOf("/system/bin/mkfifo"),
                listOf("/system/bin/toybox", "mkfifo"),
                listOf("mkfifo")
            )
            for (cmd in candidates) {
                val exe = File(cmd.first())
                if (cmd.first().startsWith("/") && (!exe.isFile || !exe.canExecute())) continue
                val ok = runCatching {
                    val p = ProcessBuilder(cmd + "--help").redirectErrorStream(true).start()
                    val done = p.waitFor(1200L, TimeUnit.MILLISECONDS)
                    if (!done) {
                        p.destroyForcibly()
                        false
                    } else {
                        p.exitValue() == 0 || p.exitValue() == 1
                    }
                }.getOrDefault(false)
                if (ok) return cmd
            }
            return null
        }

        fun ensureFifo(target: File, onLog: (String) -> Unit): Boolean {
            target.parentFile?.mkdirs()
            if (isFifo(target)) {
                runCatching { Os.chmod(target.absolutePath, 0x1B6) }
                return true
            }
            if (target.exists()) target.delete()

            val candidates = listOf(
                listOf("/system/bin/mkfifo", target.absolutePath),
                listOf("/system/bin/toybox", "mkfifo", target.absolutePath),
                listOf("mkfifo", target.absolutePath)
            )
            for (cmd in candidates) {
                val exe = File(cmd.first())
                if (cmd.first().startsWith("/") && (!exe.isFile || !exe.canExecute())) continue
                val ok = runCatching {
                    val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                    val finished = proc.waitFor(1500L, TimeUnit.MILLISECONDS)
                    if (!finished) {
                        proc.destroyForcibly()
                        false
                    } else {
                        proc.exitValue() == 0 && isFifo(target)
                    }
                }.getOrDefault(false)
                if (ok) {
                    runCatching { Os.chmod(target.absolutePath, 0x1B6) }
                    onLog("[AUDIO] Created FIFO via ${cmd.take(cmd.size - 1).joinToString(" ")}")
                    return true
                }
            }
            return false
        }
    }
}
