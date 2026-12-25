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
        val gb = when {
            tier == GuiTier.FAT -> maxOf(distro.estFatDiskGb.toDouble(), 4.5)
            distro.id == "alpine_arm64" -> 0.8
            distro.id == "chimera_arm64" -> 1.4
            else -> 2.0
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
        val cacheRoot = EntropicContracts.cacheDirRoot(context)
        if (cacheRoot.isDirectory) {
            total += dirSize(cacheRoot)
        }
        val distrosRoot = EntropicContracts.distrosDir(context)
        distrosRoot.listFiles()?.forEach { d ->
            if (d.name.endsWith(".staging")) {
                total += dirSize(d)
                return@forEach
            }
            val legacyStaging = File(d, ".staging")
            if (legacyStaging.exists()) total += dirSize(legacyStaging)
            val base = File(d, "base")
            if (base.isDirectory) {
                for (rel in PKG_CACHE_REL_PATHS) {
                    val f = File(base, rel)
                    if (f.exists()) total += dirSize(f)
                }
            }
        }
        return total
    }

    fun reclaimInternalCaches(context: Context): Long {
        val before = measureReclaimableBytes(context)
        runCatching {
            EntropicContracts.cacheDirRoot(context).listFiles()?.forEach { it.deleteRecursively() }
        }
        val distrosRoot = EntropicContracts.distrosDir(context)
        distrosRoot.listFiles()?.forEach { d ->
            if (d.name.endsWith(".staging")) {
                runCatching { d.deleteRecursively() }
                return@forEach
            }
            runCatching { File(d, ".staging").deleteRecursively() }
            val base = File(d, "base")
            if (base.isDirectory) {
                for (rel in PKG_CACHE_REL_PATHS) {
                    runCatching {
                        val dir = File(base, rel)
                        if (dir.isDirectory) {
                            dir.listFiles()?.forEach { child ->
                                if (child.name != "lock" && child.name != "partial") {
                                    child.deleteRecursively()
                                }
                            }
                        }
                    }
                }
            }
        }
        val after = measureReclaimableBytes(context)
        return (before - after).coerceAtLeast(0L)
    }

    private fun dirSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.listFiles()?.forEach { child ->
            // Avoid following symlinks inside rootfs
            val isSym = runCatching {
                val canonParent = file.canonicalFile
                val canonChild = child.canonicalFile
                canonChild.parentFile != canonParent
            }.getOrDefault(false)
            if (!isSym) sum += dirSize(child)
        }
        return sum
    }

    private val PKG_CACHE_REL_PATHS = listOf(
        "var/cache/apt/archives",
        "var/cache/pacman/pkg",
        "var/cache/xbps",
        "var/cache/apk",
        "var/cache/dnf",
        "var/cache/zypp/packages",
        "var/cache/binpkgs"
    )
}
