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

class AudioBridgeServer(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val supervisor: ContainerSupervisor
) {
    private val running = AtomicBoolean(false)
    private val trackLock = Any()
    private var readerJob: Job? = null
    private var audioTrack: AudioTrack? = null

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

        val track = runCatching {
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
            return
        }

        synchronized(trackLock) { audioTrack = track }
        running.set(true)
        val targetPath = fifoFile.absolutePath
        onLog("[AUDIO] Listening on ${fifoFile.name} (48kHz stereo, ${bufferMs}ms buffer, non-blocking)")

        readerJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(4096)
            var fd: FileDescriptor? = null
            var playing = false
            try {
                // O_RDWR | O_NONBLOCK opens FIFO immediately without blocking and avoids EOF spin when idle
                fd = Os.open(targetPath, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
                val pfd = arrayOf(StructPollfd().apply {
                    this.fd = fd
                    events = OsConstants.POLLIN.toShort()
                })
                while (isActive && running.get()) {
                    pfd[0].revents = 0
                    val ready = try {
                        Os.poll(pfd, 200)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR) continue else break
                    }
                    if (!running.get()) break
                    if (ready <= 0) {
                        if (playing) {
                            synchronized(trackLock) {
                                runCatching { audioTrack?.pause(); audioTrack?.flush() }
                            }
                            playing = false
                        }
                        continue
                    }
                    if ((pfd[0].revents.toInt() and OsConstants.POLLIN) != 0) {
                        val n = try {
                            Os.read(fd, chunk, 0, chunk.size)
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else -1
                        }
                        if (n < 0) break
                        if (n > 0) {
                            synchronized(trackLock) {
                                val t = audioTrack
                                if (t != null && running.get()) {
                                    if (!playing) {
                                        runCatching { t.play() }
                                        playing = true
                                    }
                                    runCatching { t.write(chunk, 0, n, AudioTrack.WRITE_NON_BLOCKING) }
                                }
                            }
                        }
                    }
                }
            } catch (err: Throwable) {
                if (running.get()) {
                    onLog("[AUDIO:WARN] FIFO audio loop ended: ${err.message}")
                }
            } finally {
                if (fd != null) runCatching { Os.close(fd) }
                synchronized(trackLock) {
                    runCatching { audioTrack?.pause(); audioTrack?.flush() }
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        readerJob?.cancel()
        readerJob = null
        synchronized(trackLock) {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            }
            audioTrack = null
        }
    }

    companion object {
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
