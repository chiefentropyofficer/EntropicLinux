package com.entropic.linux.ui

import android.app.ActivityManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File

/** Saves recent process deaths internally on each app start. Diagnostic only. */
class CrashReportProvider : ContentProvider() {

    companion object {
        // F6: tombstone reads + a logcat subprocess + file writes must never run on the main
        // thread at cold start — drain them on a single background daemon thread instead.
        private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "entropic-crash-io").apply { isDaemon = true }
        }
    }

    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: return true
        if (Build.VERSION.SDK_INT >= 30) {
            ioExecutor.execute {
                try {
                    save(app)
                } catch (t: Throwable) {
                    Log.e("EntropicCrash", "report failed", t)
                }
            }
        }
        return true
    }

    private fun save(app: Context) {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val out = StringBuilder("SDK ${Build.VERSION.SDK_INT} ${Build.MODEL}\n")
        for (info in am.getHistoricalProcessExitReasons(null, 0, 8)) {
            out.append("\n=== ${info.timestamp} ${info.processName} reason=${info.reason} status=${info.status}\n")
            out.append(info.description ?: "").append('\n')
            try {
                val bytes = info.traceInputStream?.use { it.readBytes() } ?: continue
                // Native tombstones are protobuf: keep the readable runs only.
                Regex("[\\x20-\\x7e]{4,}").findAll(String(bytes, Charsets.ISO_8859_1))
                    .take(500).forEach { out.append(it.value).append('\n') }
            } catch (t: Throwable) { out.append("trace unreadable: $t\n") }
        }
        out.append("\n=== LOGCAT ===\n")
        try {
            val p = ProcessBuilder("logcat", "-d", "-b", "main,crash", "-t", "400").redirectErrorStream(true).start()
            out.append(p.inputStream.bufferedReader().use { it.readText() })
        } catch (t: Throwable) { out.append("logcat failed: $t\n") }

        val dir = File(app.filesDir, "crash-reports").apply { mkdirs() }
        val name = "entropic-crash-${System.currentTimeMillis()}.txt"
        File(dir, name).writeText(out.toString())
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0
}
