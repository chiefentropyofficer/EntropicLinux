package com.entropic.linux.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.entropic.linux.EntropicContracts
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Receives forwarded Android notifications from EntropicUI (`com.entropic.linux.action.FORWARD_NOTIFICATION`)
 * and writes them into each distro node's `/tmp/entropic/notify/` spool using the unified 5-line format:
 *
 * ```
 * app
 * summary
 * body
 * urgency (0-2)
 * android_pkg
 * ```
 */
class EntropicNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_FORWARD_NOTIFICATION) return

        val app = sanitizeLine(intent.getStringExtra(EXTRA_APP).orEmpty())
        val summary = sanitizeLine(intent.getStringExtra(EXTRA_SUMMARY).orEmpty())
        val body = sanitizeLine(intent.getStringExtra(EXTRA_BODY).orEmpty())
        val urgency = intent.getIntExtra(EXTRA_URGENCY, 1).coerceIn(0, 2)
        val androidPkg = sanitizeLine(intent.getStringExtra(EXTRA_ANDROID_PKG).orEmpty())

        if (summary.isBlank() && body.isBlank()) return

        val payload = buildString {
            append(app).append('\n')
            append(summary).append('\n')
            append(body).append('\n')
            append(urgency).append('\n')
            append(androidPkg).append('\n')
        }

        val nodesRoot = File(context.filesDir, "nodes")
        val nodeDirs = nodesRoot.listFiles()?.filter { it.isDirectory } ?: return
        val fileName = "${System.currentTimeMillis()}-${seq.incrementAndGet()}.n"

        for (nodeDir in nodeDirs) {
            runCatching {
                val notifyDir = File(EntropicContracts.nodeRuntimeDir(context, nodeDir.name), "notify")
                notifyDir.mkdirs()
                val tmpFile = File(notifyDir, ".$fileName.tmp")
                val targetFile = File(notifyDir, fileName)
                tmpFile.writeText(payload, Charsets.UTF_8)
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
            }
        }
    }

    private fun sanitizeLine(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').trim()

    companion object {
        const val ACTION_FORWARD_NOTIFICATION = "com.entropic.linux.action.FORWARD_NOTIFICATION"
        const val EXTRA_APP = "app"
        const val EXTRA_SUMMARY = "summary"
        const val EXTRA_BODY = "body"
        const val EXTRA_URGENCY = "urgency"
        const val EXTRA_ANDROID_PKG = "android_pkg"
        private val seq = AtomicLong(0L)
    }
}
