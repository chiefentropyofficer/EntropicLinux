package com.entropic.linux.runtime

import android.content.Context
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GuiTier
import java.io.File

data class StorageAudit(
    val freeBytes: Long,
    val requiredBytes: Long,
    val reclaimableBytes: Long,
    val isSufficientNow: Boolean,
    val isSufficientAfterReclaim: Boolean,
    val deficitBytes: Long
) {
    fun formatGb(bytes: Long): String = "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

/**
 * Proactive Pre-Flight Storage Gate & Self-Reclaimer.
 *
 * Scans dead package manager caches inside deployed rootfses + stale staging archives
 * so the user gets a 1-tap "Reclaim X.XX GB & Deploy Now" or direct Android Storage action
 * instead of failing mid-extraction with ENOSPC.
 */
object StorageGate {

    fun requiredBytesFor(distro: DistroDefinition, tier: GuiTier): Long {
        val gb = when (tier) {
            GuiTier.FAT -> maxOf(distro.estFatDiskGb.toDouble(), 4.5)
            GuiTier.ENTROPIC -> when (distro.id) {
                "alpine_arm64" -> 0.9
                "chimera_arm64" -> 1.5
                else -> 2.1
            }
            GuiTier.THIN -> when (distro.id) {
                "alpine_arm64" -> 0.8
                "chimera_arm64" -> 1.4
                else -> 2.0
            }
        }
        return (gb * 1024.0 * 1024.0 * 1024.0).toLong()
    }

    fun audit(context: Context, caps: DeviceCaps, distro: DistroDefinition, tier: GuiTier): StorageAudit {
        val req = requiredBytesFor(distro, tier)
        val free = caps.freeStorageBytes.coerceAtLeast(0L)
        val reclaimable = measureReclaimableBytes(context)
        val sufficientNow = free >= req
        val sufficientAfter = (free + reclaimable) >= req
        val deficit = (req - free).coerceAtLeast(0L)
        return StorageAudit(
            freeBytes = free,
            requiredBytes = req,
            reclaimableBytes = reclaimable,
            isSufficientNow = sufficientNow,
            isSufficientAfterReclaim = sufficientAfter,
            deficitBytes = deficit
        )
    }

    fun measureReclaimableBytes(context: Context): Long {
        var total = 0L
        val cacheRoot = EntropicContracts.resolveSafeSubdirNoFollow(context.filesDir, EntropicContracts.DIR_CACHE)
        if (cacheRoot != null) {
            total += dirSize(cacheRoot)
        }
        val distrosRoot = EntropicContracts.resolveSafeSubdirNoFollow(context.filesDir, EntropicContracts.DIR_DISTROS)
        distrosRoot?.list()?.forEach { dName ->
            val d = File(distrosRoot, dName)
            val dStat = runCatching { android.system.Os.lstat(d.absolutePath) }.getOrNull() ?: return@forEach
            if (android.system.OsConstants.S_ISLNK(dStat.st_mode)) return@forEach
            if (dName.endsWith(".staging")) {
                total += dirSize(d)
                return@forEach
            }
            if (!android.system.OsConstants.S_ISDIR(dStat.st_mode)) return@forEach
            EntropicContracts.resolveSafeSubdirNoFollow(d, ".staging")?.let { total += dirSize(it) }
            val base = EntropicContracts.resolveSafeSubdirNoFollow(d, "base")
            if (base != null) {
                for (rel in PKG_CACHE_REL_PATHS) {
                    val f = EntropicContracts.resolveSafeSubdirNoFollow(base, rel)
                    if (f != null) total += dirSize(f)
                }
            }
        }
        return total
    }

    fun reclaimInternalCaches(context: Context): Long {
        val before = measureReclaimableBytes(context)
        runCatching {
            val cacheRoot = EntropicContracts.resolveSafeSubdirNoFollow(context.filesDir, EntropicContracts.DIR_CACHE)
            cacheRoot?.list()?.forEach { name ->
                EntropicContracts.deleteTreeSafely(File(cacheRoot, name), context.filesDir)
            }
        }
        val distrosRoot = EntropicContracts.resolveSafeSubdirNoFollow(context.filesDir, EntropicContracts.DIR_DISTROS)
        distrosRoot?.list()?.forEach { dName ->
            val d = File(distrosRoot, dName)
            val dStat = runCatching { android.system.Os.lstat(d.absolutePath) }.getOrNull() ?: return@forEach
            if (dName.endsWith(".staging")) {
                runCatching { EntropicContracts.deleteTreeSafely(d, context.filesDir) }
                return@forEach
            }
            if (android.system.OsConstants.S_ISLNK(dStat.st_mode) || !android.system.OsConstants.S_ISDIR(dStat.st_mode)) {
                return@forEach
            }
            runCatching { EntropicContracts.deleteTreeSafely(File(d, ".staging"), context.filesDir) }
            val base = EntropicContracts.resolveSafeSubdirNoFollow(d, "base")
            if (base != null) {
                for (rel in PKG_CACHE_REL_PATHS) {
                    runCatching {
                        val dir = EntropicContracts.resolveSafeSubdirNoFollow(base, rel) ?: return@runCatching
                        dir.list()?.forEach { childName ->
                            if (childName != "lock" && childName != "partial") {
                                EntropicContracts.deleteTreeSafely(File(dir, childName), context.filesDir)
                            }
                        }
                    }
                }
            }
        }
        val after = measureReclaimableBytes(context)
        return (before - after).coerceAtLeast(0L)
    }

    private fun dirSize(root: File): Long {
        val rootStat = runCatching { android.system.Os.lstat(root.absolutePath) }.getOrNull() ?: return 0L
        if (android.system.OsConstants.S_ISLNK(rootStat.st_mode)) return 0L
        if (!android.system.OsConstants.S_ISDIR(rootStat.st_mode)) return rootStat.st_size.coerceAtLeast(0L)
        val rootDev = rootStat.st_dev
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        var sum = 0L
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val names = dir.list() ?: continue
            for (name in names) {
                val child = File(dir, name)
                val cst = runCatching { android.system.Os.lstat(child.absolutePath) }.getOrNull() ?: continue
                if (android.system.OsConstants.S_ISLNK(cst.st_mode)) continue
                if (android.system.OsConstants.S_ISDIR(cst.st_mode)) {
                    if (cst.st_dev == rootDev) stack.addLast(child)
                } else {
                    sum += cst.st_size.coerceAtLeast(0L)
                }
            }
        }
        return sum
    }

    private val PKG_CACHE_REL_PATHS = listOf(
        "var/cache/apt/archives",
        "var/cache/pacman/pkg",
        "var/cache/xbps",
        "var/cache/apk",
        "var/cache/dnf",
        "var/cache/libdnf5", // D3: dnf5's actual cache location (Fedora 41+)
        "var/cache/zypp/packages",
        "var/cache/binpkgs"
    )
}
