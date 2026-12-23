package com.entropic.linux.runtime

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.system.Os
import android.system.OsConstants
import com.entropic.linux.EntropicContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AudioBridgeServer(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val supervisor: ContainerSupervisor
) {
    private val running = AtomicBoolean(false)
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

        audioTrack = track
        running.set(true)
        onLog("[AUDIO] Listening on ${fifoFile.name} (48kHz stereo, ${bufferMs}ms buffer)")

        readerJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(4096)
            while (isActive && running.get()) {
                try {
                    FileInputStream(fifoFile).use { fis ->
                        track.play()
                        while (isActive && running.get()) {
                            val n = fis.read(chunk)
                            if (n <= 0) break
                            track.write(chunk, 0, n, AudioTrack.WRITE_BLOCKING)
                        }
                    }
                    runCatching { track.pause(); track.flush() }
                } catch (err: Throwable) {
                    if (running.get()) {
                        onLog("[AUDIO:WARN] FIFO stream reset: ${err.message}")
                        Thread.sleep(250L)
                    }
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        readerJob?.cancel()
        readerJob = null
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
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
