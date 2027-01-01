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

        // R8-6: onReceive runs on the MAIN thread — refreshNow (multi-file IO + JSON
        // parses) and the spool writes moved to the background drain below; goAsync()
        // keeps the broadcast alive until it completes (the receiver context stays valid
        // until finish()).
        val pending = goAsync()
        ioExecutor.execute {
            try {
                // R7-P6c: this used to forward into EVERY directory under files/nodes/<id> —
                // including uninstalled/stopped distros with no reader — and via nodeRuntimeDir's
                // mkdirs() it re-created deleted node trees back into being, growing a spool
                // nobody ever drains. Filter to LIVE nodes, never resurrect a runtime dir that
                // does not exist, and cap the per-node spool.
                val liveIds = runCatching {
                    DistroStateHub.refreshNow(context).liveHydrants.map { it.distroId }
                }.getOrDefault(emptyList())
                if (liveIds.isEmpty()) return@execute

                val fileName = "${System.currentTimeMillis()}-${seq.incrementAndGet()}.n"

                for (distroId in liveIds) {
                    runCatching {
                        // Built WITHOUT the nodeRuntimeDir() helper on purpose: that helper
                        // mkdirs()s and would resurrect a deleted tree. A dead node simply
                        // gets no spool write.
                        val runtimeDir = File(
                            File(File(File(context.filesDir, "nodes"), distroId), EntropicContracts.DIR_TMP),
                            EntropicContracts.REL_ENTROPIC_TMP
                        )
                        if (!runtimeDir.isDirectory) return@runCatching
                        val notifyDir = File(runtimeDir, "notify")
                        if (!notifyDir.isDirectory && !notifyDir.mkdirs()) return@runCatching
                        val tmpFile = File(notifyDir, ".$fileName.tmp")
                        val targetFile = File(notifyDir, fileName)
                        tmpFile.writeText(payload, Charsets.UTF_8)
                        if (!tmpFile.renameTo(targetFile)) {
                            tmpFile.delete()
                            return@runCatching
                        }
                        // Cap the spool: names are timestamp-prefixed, so lexicographic order is
                        // chronological — keep the newest SPOOL_CAP entries, drop the oldest.
                        val spooled = notifyDir.listFiles { f -> f.isFile && f.name.endsWith(".n") }
                            ?.sortedBy { it.name }
                        if (spooled != null && spooled.size > SPOOL_CAP) {
                            spooled.take(spooled.size - SPOOL_CAP).forEach { it.delete() }
                        }
                    }
                }
            } finally {
                pending.finish()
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
        /** R7-P6c: spool cap per node — notifications for a distro nobody opens are bounded. */
        private const val SPOOL_CAP = 64
        /** R8-6: the goAsync() drain thread — onReceive itself must not do file IO. */
        private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "entropic-notify-io").apply { isDaemon = true }
        }
        private val seq = AtomicLong(0L)
    }
}
