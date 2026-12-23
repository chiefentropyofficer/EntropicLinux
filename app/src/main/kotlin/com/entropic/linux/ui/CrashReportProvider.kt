package com.entropic.linux.ui

import android.app.ActivityManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast

/** Saves recent process deaths to Downloads on each app start. Diagnostic only. */
class CrashReportProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: return true
        if (Build.VERSION.SDK_INT >= 30) {
            try { save(app) } catch (t: Throwable) { Log.e("EntropicCrash", "report failed", t) }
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

        val name = "entropic-crash-${System.currentTimeMillis()}.txt"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        app.contentResolver.openOutputStream(uri)?.use { it.write(out.toString().toByteArray()) }
        Toast.makeText(app, "Crash report saved to Downloads/$name", Toast.LENGTH_LONG).show()
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0
}
