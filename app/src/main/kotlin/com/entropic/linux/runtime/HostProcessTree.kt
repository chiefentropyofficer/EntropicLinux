package com.entropic.linux.runtime

import java.io.File

/**
 * Host-side process-tree helpers shared by the container supervisor and the diagnostics
 * runner.
 *
 * Killing only the wrapper `Process` (via `destroyForcibly()`) leaves every guest child
 * running: under proot the guest tree (Xvfb, dbus-daemon, presentd, WMs, user apps) lives
 * as host-side children of the wrapper, and a SIGKILLed wrapper cannot clean up its
 * tracees — they are reparented and keep running indefinitely. Timeouts therefore must
 * kill the whole tree.
 */
internal object HostProcessTree {

    /** Reflection into ART-internal ProcessImpl.pid (no public pid getter at SDK 36). Fail-soft null. */
    fun processPid(proc: Process): Int? = runCatching {
        val f = proc.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        val p = f.getInt(proc)
        if (p > 1) p else null
    }.getOrNull()

    /** All descendant pids of [rootPid] by walking /proc stat (ppid edges). */
    fun descendantPids(rootPid: Int?, excludeDefunct: Boolean = false): Set<Int> {
        if (rootPid == null || rootPid <= 1) return emptySet()
        val childrenMap = HashMap<Int, MutableList<Int>>()
        val livePids = HashSet<Int>()
        runCatching {
            val procDir = File("/proc")
            procDir.listFiles()?.forEach { entry ->
                val name = entry.name
                if (name.isEmpty() || !name.all { it.isDigit() }) return@forEach
                val pid = name.toIntOrNull() ?: return@forEach
                val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
                val rp = stat.lastIndexOf(')')
                if (rp <= 0 || rp + 2 >= stat.length) return@forEach
                val tailParts = stat.substring(rp + 2).trim().split(Regex("\\s+"))
                val state = tailParts.getOrNull(0) ?: ""
                val ppid = tailParts.getOrNull(1)?.toIntOrNull() ?: return@forEach
                childrenMap.getOrPut(ppid) { mutableListOf() }.add(pid)
                if (!excludeDefunct || (state != "Z" && state != "X")) {
                    livePids.add(pid)
                }
            }
        }
        val result = LinkedHashSet<Int>()
        val visited = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        visited.add(rootPid)
        queue.addLast(rootPid)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val kids = childrenMap[cur] ?: continue
            for (k in kids) {
                if (visited.add(k)) {
                    if (!excludeDefunct || k in livePids) {
                        result.add(k)
                    }
                    queue.addLast(k)
                }
            }
        }
        return result
    }

    /**
     * SIGKILL the full tree (guest descendants first, then the wrapper) and close the
     * process streams. Used by bounded watchdogs so a hung guest command never leaves
     * orphaned processes (e.g. dpkg holding /var/lib/dpkg/lock inside the rootfs).
     */
    fun killTreeForcibly(proc: Process) {
        val myPid = android.os.Process.myPid()
        val rootPid = processPid(proc)
        val targets = LinkedHashSet<Int>()
        targets.addAll(descendantPids(rootPid))
        targets.remove(myPid)
        for (pid in targets) {
            runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) }
        }
        runCatching { proc.destroyForcibly() }
        runCatching { proc.inputStream.close() }
        runCatching { proc.outputStream.close() }
        runCatching { proc.errorStream.close() }
    }
}
