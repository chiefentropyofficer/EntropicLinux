package com.entropic.linux.runtime

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Log
import java.io.File

/**
 * Mount-safe filesystem teardown. ALL recursive deletion in this app MUST go through here.
 *
 * ROOT CAUSE THIS REPLACES:
 *   kotlin.io `File.deleteRecursively()` walks with `File.isDirectory()`, which FOLLOWS
 *   symlinks. Guest rootfses contained links like `home/entropic/Pictures -> /sdcard/DCIM`.
 *   On the host that absolute target is the user's REAL Android storage, so any
 *   deleteRecursively() of a rootfs (re-deploy promotion, wipe, snapshot restore, staging
 *   cleanup, cache reclaim) descended through the link and erased DCIM/Movies/Download/Documents.
 *
 * SEMANTICS (same contract as unmounting an exFAT volume, then removing the mountpoint):
 *   1. Symlinks are unlinked AS LINKS. Their targets are never resolved or entered.
 *   2. Anything on a different device (st_dev) than the root is a foreign volume
 *      (bind / FUSE / sdcardfs mount). It is never entered, modified or removed.
 *   3. The root itself must canonically live in app-private internal storage
 *      (/data/data, /data/user, /data/user_de). Shared/external storage roots are refused.
 *   4. Only regular files, fifos, sockets, links and directories physically inside the
 *      tree are removed. Directories that still contain a foreign mount simply survive
 *      (rmdir fails with ENOTEMPTY / EBUSY) instead of being force-removed.
 */
object SafeFs {
    private const val TAG = "EntropicSafeFs"
    private const val MAX_DEPTH = 512

    private val ALLOWED_ROOT_PREFIXES = listOf("/data/data/", "/data/user/", "/data/user_de/")
    private val FORBIDDEN_PREFIXES = listOf(
        "/storage", "/sdcard", "/mnt", "/data/media", "/proc", "/sys", "/dev", "/system", "/apex"
    )

    data class Report(
        var removed: Int = 0,
        var linksUnlinked: Int = 0,
        var foreignSkipped: Int = 0,
        var errors: Int = 0
    )

    fun lstatOrNull(path: String): StructStat? = try {
        Os.lstat(path)
    } catch (_: ErrnoException) {
        null
    }

    fun isSymlink(f: File): Boolean = lstatOrNull(f.absolutePath)?.let { OsConstants.S_ISLNK(it.st_mode) } == true

    /** True only for paths canonically inside app-private internal storage. */
    fun isDeletableRoot(f: File): Boolean {
        val canonical = runCatching { f.canonicalPath }.getOrNull() ?: return false
        val absolute = f.absolutePath
        for (p in FORBIDDEN_PREFIXES) {
            if (canonical == p || canonical.startsWith("$p/") || absolute == p || absolute.startsWith("$p/")) return false
        }
        return ALLOWED_ROOT_PREFIXES.any { canonical.startsWith(it) }
    }

    /**
     * Remove [root] without ever crossing a symlink or a mount boundary.
     * Returns true when [root] no longer exists afterwards.
     */
    fun deleteTree(root: File, report: Report = Report()): Boolean {
        val path = root.absolutePath
        val st = lstatOrNull(path) ?: return true
        if (OsConstants.S_ISLNK(st.st_mode)) {
            // Root is itself a link: drop the link, never its target.
            unlink(path, report, isLink = true)
            return lstatOrNull(path) == null
        }
        if (!isDeletableRoot(root)) {
            Log.e(TAG, "REFUSED deleteTree, canonical target escapes app storage: $path")
            report.errors++
            return false
        }
        if (!OsConstants.S_ISDIR(st.st_mode)) {
            unlink(path, report, isLink = false)
            return lstatOrNull(path) == null
        }
        deleteDirContents(path, st.st_dev, report, 0)
        rmdir(path, report)
        if (report.foreignSkipped > 0) {
            Log.w(TAG, "deleteTree($path): left ${report.foreignSkipped} foreign-volume entries untouched")
        }
        return lstatOrNull(path) == null
    }

    /** Empties [dir] (keeps the dir itself) with the same guarantees as [deleteTree]. */
    fun deleteChildren(dir: File, report: Report = Report()): Report {
        val st = lstatOrNull(dir.absolutePath) ?: return report
        if (!OsConstants.S_ISDIR(st.st_mode) || !isDeletableRoot(dir)) {
            report.errors++
            return report
        }
        deleteDirContents(dir.absolutePath, st.st_dev, report, 0)
        return report
    }

    /** Size of a tree, counting only bytes physically inside it (no links, no foreign mounts). */
    fun treeSize(root: File): Long {
        val st = lstatOrNull(root.absolutePath) ?: return 0L
        if (OsConstants.S_ISLNK(st.st_mode)) return 0L
        if (!OsConstants.S_ISDIR(st.st_mode)) return st.st_size
        return sizeOf(root.absolutePath, st.st_dev, 0)
    }

    /**
     * Prepares an empty mountpoint inside a guest rootfs, the way you'd mkdir a mount target
     * for a removable drive. Legacy symlinks (e.g. -> /sdcard/DCIM) are unlinked as links.
     * Returns true if [dir] is now an empty real directory usable as a bind target.
     */
    fun prepareMountpoint(dir: File): Boolean {
        val path = dir.absolutePath
        val st = lstatOrNull(path)
        if (st != null && OsConstants.S_ISLNK(st.st_mode)) {
            runCatching { Os.remove(path) }
        } else if (st != null && !OsConstants.S_ISDIR(st.st_mode)) {
            return false
        }
        if (!dir.isDirectory && !dir.mkdirs()) return false
        // Non-empty real dir: guest data lives here; don't shadow it with a mount.
        return dir.list()?.isEmpty() == true
    }

    private fun deleteDirContents(dir: String, rootDev: Long, report: Report, depth: Int) {
        if (depth > MAX_DEPTH) {
            report.errors++
            return
        }
        val names = File(dir).list() ?: run {
            report.errors++
            return
        }
        for (name in names) {
            val child = "$dir/$name"
            val cst = lstatOrNull(child) ?: continue
            when {
                OsConstants.S_ISLNK(cst.st_mode) -> unlink(child, report, isLink = true)
                cst.st_dev != rootDev -> report.foreignSkipped++ // mounted volume: hands off
                OsConstants.S_ISDIR(cst.st_mode) -> {
                    deleteDirContents(child, rootDev, report, depth + 1)
                    rmdir(child, report)
                }
                else -> unlink(child, report, isLink = false)
            }
        }
    }

    private fun sizeOf(dir: String, rootDev: Long, depth: Int): Long {
        if (depth > MAX_DEPTH) return 0L
        var sum = 0L
        val names = File(dir).list() ?: return 0L
        for (name in names) {
            val child = "$dir/$name"
            val cst = lstatOrNull(child) ?: continue
            if (OsConstants.S_ISLNK(cst.st_mode) || cst.st_dev != rootDev) continue
            sum += if (OsConstants.S_ISDIR(cst.st_mode)) sizeOf(child, rootDev, depth + 1) else cst.st_size
        }
        return sum
    }

    private fun unlink(path: String, report: Report, isLink: Boolean) {
        try {
            Os.remove(path) // remove(3) on a non-directory == unlink(2): never follows the final component
            if (isLink) report.linksUnlinked++ else report.removed++
        } catch (e: ErrnoException) {
            report.errors++
        }
    }

    private fun rmdir(path: String, report: Report) {
        try {
            Os.remove(path) // remove(3) on a directory == rmdir(2): fails (ENOTEMPTY/EBUSY) if a foreign mount survives inside: intended
            report.removed++
        } catch (_: ErrnoException) {
        }
    }
}

/** Drop-in, mount-safe replacement for kotlin.io File.deleteRecursively(). */
fun File.deleteTreeSafely(): Boolean = SafeFs.deleteTree(this)
