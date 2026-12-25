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
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val desiredBytes = ((sampleRate * 4L * bufferMs.coerceIn(30, 120)) / 1000L).toInt()
        val bufferBytes = maxOf(minBuf, desiredBytes)

        val track = createAudioTrack(sampleRate, bufferBytes, onLog) ?: return

        val pipeFds = runCatching { Os.pipe() }.getOrNull()
        val myGen = generation.incrementAndGet()
        synchronized(trackLock) { audioTrack = track }
        synchronized(pipeLock) {
            wakePipeRead = pipeFds?.getOrNull(0)
            wakePipeWrite = pipeFds?.getOrNull(1)
        }
        running.set(true)
        val targetPath = fifoFile.absolutePath
        onLog("[AUDIO] Listening on ${fifoFile.name} (48kHz stereo S16_LE, ${bufferMs}ms buffer, hardware-paced blocking write)")

        readerJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(4096)
            var fd: FileDescriptor? = null
            var playing = false
            var consecutiveRebuilds = 0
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
                        Os.poll(pfds, 500)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR) continue else break
                    }
                    if (!running.get() || generation.get() != myGen) break
                    if (pfds.size > 1 && (pfds[1].revents.toInt() and (OsConstants.POLLIN or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0) {
                        break
                    }
                    if (ready <= 0) {
                        if (playing) {
                            synchronized(trackLock) {
                                if (generation.get() == myGen) {
                                    runCatching { audioTrack?.pause(); audioTrack?.flush() }
                                }
                            }
                            playing = false
                        }
                        continue
                    }
                    if ((pfds[0].revents.toInt() and OsConstants.POLLIN) != 0) {
                        val n = try {
                            Os.read(fd, chunk, 0, chunk.size)
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else -1
                        }
                        if (n < 0) break
                        if (n > 0) {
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
                            // WRITE_BLOCKING outside trackLock naturally backpressures the Linux FIFO
                            // at exact 48 kHz Android AAudio hardware clock speed (true A/V sync for MLT/Kdenlive).
                            while (off < n && running.get() && generation.get() == myGen) {
                                val written = runCatching {
                                    activeTrack.write(chunk, off, n - off, AudioTrack.WRITE_BLOCKING)
                                }.getOrDefault(AudioTrack.ERROR_DEAD_OBJECT)
                                if (written > 0) {
                                    off += written
                                    consecutiveRebuilds = 0
                                    continue
                                }
                                if (written == AudioTrack.ERROR_DEAD_OBJECT || written == AudioTrack.ERROR_INVALID_OPERATION) {
                                    if (consecutiveRebuilds >= MAX_ROUTE_REBUILDS) {
                                        onLog("[AUDIO:WARN] AudioTrack disconnected (err=$written); dropping chunk after $MAX_ROUTE_REBUILDS rebuild attempts.")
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
                                    try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
                                }
                                break
                            }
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
                synchronized(trackLock) {
                    if (generation.get() == myGen) {
                        runCatching { audioTrack?.pause(); audioTrack?.flush() }
                    }
                }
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
        synchronized(trackLock) {
            releaseTrackSafely(audioTrack)
            audioTrack = null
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
