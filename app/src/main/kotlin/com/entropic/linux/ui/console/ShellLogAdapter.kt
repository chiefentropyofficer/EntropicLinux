package com.entropic.linux.ui.console

import android.graphics.Typeface
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.entropic.linux.R

enum class LogSeverity {
    INFO, STAGE, WARN, ERROR
}

enum class LogFilter {
    ALL, WARN_AND_ERR, ERR_ONLY
}

data class ShellLogLine(
    val text: String,
    val severity: LogSeverity
)

class ShellLogAdapter : RecyclerView.Adapter<ShellLogAdapter.LogVH>() {

    // ArrayDeque: the head-evict at the 5000-line cap was an O(n) ArrayList shift PER
    // appended line — a 30k-line deploy stream paid 30k x 5000 element moves plus a
    // RecyclerView notify each, all on the UI thread exactly while the user watches.
    private val allLines = ArrayDeque<ShellLogLine>(1024)
    private val visibleLines = ArrayDeque<ShellLogLine>(1024)
    private var filter: LogFilter = LogFilter.ALL

    fun appendLine(raw: String) {
        val line = ShellLogLine(raw, classify(raw))
        if (allLines.size >= MAX_LINES) {
            allLines.removeFirst()
        }
        allLines.addLast(line)
        if (matchesFilter(line)) {
            if (visibleLines.size >= MAX_LINES) {
                visibleLines.removeFirst()
                notifyItemRemoved(0)
            }
            visibleLines.addLast(line)
            notifyItemInserted(visibleLines.lastIndex)
        }
    }

    fun setFilter(newFilter: LogFilter) {
        if (filter == newFilter) return
        filter = newFilter
        visibleLines.clear()
        allLines.filterTo(visibleLines, ::matchesFilter)
        notifyDataSetChanged()
    }

    fun clear() {
        allLines.clear()
        visibleLines.clear()
        notifyDataSetChanged()
    }

    fun dumpPlainText(): String = allLines.joinToString("\n") { it.text }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogVH {
        val tv = TextView(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(10, 2, 10, 2)
            setTextIsSelectable(true)
        }
        return LogVH(tv)
    }

    override fun onBindViewHolder(holder: LogVH, position: Int) {
        val item = visibleLines[position]
        val ctx = holder.textView.context
        val colorRes = when (item.severity) {
            LogSeverity.STAGE -> R.color.entropic_cyan
            LogSeverity.WARN -> R.color.entropic_amber
            LogSeverity.ERROR -> R.color.entropic_crimson
            LogSeverity.INFO -> R.color.entropic_text_primary
        }
        holder.textView.setTextColor(ContextCompat.getColor(ctx, colorRes))
        holder.textView.text = item.text
    }

    override fun getItemCount(): Int = visibleLines.size

    private fun matchesFilter(line: ShellLogLine): Boolean = when (filter) {
        LogFilter.ALL -> true
        LogFilter.WARN_AND_ERR -> line.severity == LogSeverity.WARN || line.severity == LogSeverity.ERROR
        LogFilter.ERR_ONLY -> line.severity == LogSeverity.ERROR
    }

    private fun classify(raw: String): LogSeverity {
        val upper = raw.uppercase()
        return when {
            upper.contains(":ERR]") || upper.contains("[FATAL") || upper.contains("[DIAG:FAIL]") ||
                APT_ERR_REGEX.containsMatchIn(raw) ||
                upper.contains("ERROR:") || upper.contains("MISMATCH") ||
                upper.contains("FAILED:") -> LogSeverity.ERROR
            upper.contains(":WARN]") || upper.contains("WARNING:") ||
                upper.contains("CIRCUIT-BREAKER") -> LogSeverity.WARN
            upper.contains("[ENTROPIC:STAGE") || upper.contains("[ENTROPIC:COMPLETE") ||
                upper.contains("[DEPLOY:OK]") || upper.contains("[RESOLVER] LOCKED") ||
                upper.contains("[DIAG:SECTION") || upper.contains("[DIAG:PASS]") ||
                upper.contains("[DIAG:SUMMARY]") -> LogSeverity.STAGE
            else -> LogSeverity.INFO
        }
    }

    class LogVH(val textView: TextView) : RecyclerView.ViewHolder(textView)

    companion object {
        private const val MAX_LINES = 5000
        private val APT_ERR_REGEX = Regex("(?m)^E: ")
    }
}
