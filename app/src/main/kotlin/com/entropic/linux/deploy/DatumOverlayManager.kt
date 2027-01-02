package com.entropic.linux.deploy

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.entropic.linux.EntropicContracts
import java.io.File
import java.security.MessageDigest

data class OverlayInstallResult(
    val ok: Boolean,
    val versionSha: String,
    val upgraded: Boolean,
    val detail: String
)

/**
 * Atomic, versioned installer for the ENTROPIC // DATUM guest overlay (/opt/entropic/datum).
 *
 * Implements Part C §5 of the DATUM GUI Build Spec:
 *  - Verifies bundled asset `datum-overlay.tar.gz` against `datum-overlay.sha256`.
 *  - Extracts into `<rootfs>/opt/entropic/datum.d/<sha16>.staging` via bundled `libbsdtar.so`.
 *  - Atomically promotes staging -> `datum.d/<sha16>` and atomically swaps symlink
 *    `<rootfs>/opt/entropic/datum` -> relative target `datum.d/<sha16>` via `Os.symlink` + `Os.rename`.
 *  - Retains strictly one previous version in `datum.d/` for instant rollback and prunes older
 *    versions using symlink-safe [EntropicContracts.deleteTreeSafely].
 */
class DatumOverlayManager(
    private val context: Context,
    private val bsdtarBin: File
) {
    fun ensureInstalled(
        rootfsDir: File,
        onLog: (String) -> Unit = {}
    ): OverlayInstallResult {
        val expectedShaFull = readExpectedAssetSha256(context)
            ?: return OverlayInstallResult(
                ok = false,
                versionSha = "",
                upgraded = false,
                detail = "Missing or invalid asset $ASSET_OVERLAY_SHA256"
            )
        val versionSha = expectedShaFull.take(16)
        val optEntropic = ensureRealSubdir(rootfsDir, "opt", "entropic")
            ?: return OverlayInstallResult(
                ok = false,
                versionSha = versionSha,
                upgraded = false,
                detail = "Refused unsafe/symlinked opt/entropic path inside ${rootfsDir.name}"
            )
        val datumLink = File(optEntropic, "datum")
        val datumStore = ensureRealSubdir(optEntropic, "datum.d")
            ?: return OverlayInstallResult(
                ok = false,
                versionSha = versionSha,
                upgraded = false,
                detail = "Refused unsafe/symlinked datum.d path inside ${rootfsDir.name}"
            )

        val targetRel = "datum.d/$versionSha"
        val versionDir = File(datumStore, versionSha)
        val readyMarker = File(versionDir, READY_MARKER)
        val fontsConf = File(versionDir, "etc/fonts/fonts.conf")

        // O(1) fast-path: symlink already points at this verified version
        val currentLinkTarget = runCatching { Os.readlink(datumLink.absolutePath) }.getOrNull()
        if (currentLinkTarget == targetRel && readyMarker.isFile && fontsConf.isFile) {
            return OverlayInstallResult(
                ok = true,
                versionSha = versionSha,
                upgraded = false,
                detail = "DATUM overlay $versionSha already current"
            )
        }

        // Track current live version so strictly one previous version is kept after atomic swap
        val previousVersion = currentLinkTarget
            ?.removePrefix("datum.d/")
            ?.takeIf { it.isNotBlank() && it != versionSha && !it.contains('/') && it != "." && it != ".." }

        // Materialize versionDir if not already extracted & marked ready
        if (!readyMarker.isFile || !fontsConf.isFile) {
            if (!bsdtarBin.isFile || !bsdtarBin.canExecute()) {
                return OverlayInstallResult(
                    ok = false,
                    versionSha = versionSha,
                    upgraded = false,
                    detail = "libbsdtar.so missing or non-executable; cannot install DATUM overlay"
                )
            }
            val cachedArchive = acquireVerifiedAssetArchive(expectedShaFull, versionSha)
                ?: return OverlayInstallResult(
                    ok = false,
                    versionSha = versionSha,
                    upgraded = false,
                    detail = "DATUM overlay asset digest verification failed (expected $versionSha)"
                )

            val stagingDir = File(datumStore, "$versionSha.staging.${Process.myPid()}.${Thread.currentThread().id}")
            if (stagingDir.exists()) {
                EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
            }
            if (!stagingDir.mkdirs()) {
                return OverlayInstallResult(
                    ok = false,
                    versionSha = versionSha,
                    upgraded = false,
                    detail = "Failed creating staging dir ${stagingDir.name}"
                )
            }

            val extractCode = runBsdtarExtract(cachedArchive, stagingDir, onLog)
            if (extractCode != 0 || !File(stagingDir, "etc/fonts/fonts.conf").isFile) {
                EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
                return OverlayInstallResult(
                    ok = false,
                    versionSha = versionSha,
                    upgraded = false,
                    detail = "libbsdtar.so extraction failed for DATUM overlay (exit=$extractCode)"
                )
            }

            // Ensure managed theme-sync helper is executable inside the extracted overlay
            val syncBin = File(stagingDir, "bin/entropic-theme-sync.sh")
            if (syncBin.isFile) {
                runCatching { Os.chmod(syncBin.absolutePath, 0x1ED) }
            }

            // R14 (audit M-47/DT-8): the tarball ships an internal MANIFEST.sha256 over
            // every other entry, but NOTHING consumed it — the host verified the outer
            // asset sha before extraction and then trusted the extracted bytes forever
            // (the ready-marker fast path checks file EXISTENCE, not content), so
            // partial extraction or post-extract corruption of any theme/font/binary
            // was undetectable at runtime. Verify per-file digests now; any mismatch
            // fails the install loudly so the next attempt re-extracts.
            val manifest = File(stagingDir, "MANIFEST.sha256")
            if (manifest.isFile) {
                val digestOk = runCatching {
                    val expected = HashMap<String, String>()
                    manifest.readLines().forEach { line ->
                        val parts = line.trim().split("  ", limit = 2)
                        if (parts.size == 2 && parts[0].length == 64) expected[parts[1]] = parts[0].lowercase()
                    }
                    expected.all { (rel, want) ->
                        val f = File(stagingDir, rel)
                        if (!f.isFile) return@all false
                        val got = com.entropic.linux.deploy.RootfsManager.sha256Hex(f)
                        got.equals(want, ignoreCase = true)
                    }
                }.getOrDefault(false)
                if (!digestOk) {
                    EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
                    return OverlayInstallResult(
                        ok = false,
                        versionSha = versionSha,
                        upgraded = false,
                        detail = "DATUM overlay internal MANIFEST verification failed (corrupt extraction)"
                    )
                }
            }

            File(stagingDir, READY_MARKER).writeText("$expectedShaFull\n", Charsets.UTF_8)

            // Promote staging -> datum.d/<sha16> cleanly
            if (versionDir.exists()) {
                EntropicContracts.deleteTreeSafely(versionDir, context.filesDir)
            }
            val promoted = runCatching {
                Os.rename(stagingDir.absolutePath, versionDir.absolutePath)
                true
            }.getOrDefault(false)
            if (!promoted) {
                EntropicContracts.deleteTreeSafely(stagingDir, context.filesDir)
                return OverlayInstallResult(
                    ok = false,
                    versionSha = versionSha,
                    upgraded = false,
                    detail = "Failed promoting DATUM overlay staging dir -> $versionSha"
                )
            }
        }

        // If an older non-symlink directory occupies opt/entropic/datum, remove it safely before rename()
        val existingStat = runCatching { Os.lstat(datumLink.absolutePath) }.getOrNull()
        if (existingStat != null && OsConstants.S_ISDIR(existingStat.st_mode) && !OsConstants.S_ISLNK(existingStat.st_mode)) {
            if (!EntropicContracts.deleteTreeSafely(datumLink, context.filesDir)) {
                return OverlayInstallResult(
                    ok = false,
                    versionSha = versionSha,
                    upgraded = false,
                    detail = "Refused replacing legacy directory at opt/entropic/datum"
                )
            }
        }

        // Atomic symlink replacement: create temp symlink in opt/entropic, then rename(2) over `datum`
        val tmpLink = File(optEntropic, ".datum.link.tmp.${Process.myPid()}.${Thread.currentThread().id}")
        runCatching { Os.remove(tmpLink.absolutePath) }
        val swapped = runCatching {
            Os.symlink(targetRel, tmpLink.absolutePath)
            Os.rename(tmpLink.absolutePath, datumLink.absolutePath)
            true
        }.getOrElse { err ->
            runCatching { Os.remove(tmpLink.absolutePath) }
            onLog("[DATUM:ERR] Atomic symlink swap failed: ${err.message}")
            false
        }
        if (!swapped) {
            return OverlayInstallResult(
                ok = false,
                versionSha = versionSha,
                upgraded = false,
                detail = "Atomic symlink swap failed for opt/entropic/datum -> $targetRel"
            )
        }

        pruneOldVersions(datumStore, keepActive = versionSha, keepPrevious = previousVersion)
        onLog("[DATUM:OK] Overlay installed atomically -> /opt/entropic/datum -> $targetRel")
        return OverlayInstallResult(
            ok = true,
            versionSha = versionSha,
            upgraded = true,
            detail = "Installed DATUM overlay $versionSha"
        )
    }

    private fun pruneOldVersions(datumStore: File, keepActive: String, keepPrevious: String?) {
        val entries = datumStore.listFiles()?.toList().orEmpty()
        val resolvedPrevious = keepPrevious?.takeIf { File(datumStore, it).isDirectory }
            ?: entries
                .filter { it.name != keepActive && !it.name.contains(".staging") && File(it, READY_MARKER).isFile }
                .maxByOrNull { it.lastModified() }
                ?.name

        val keepNames = buildSet {
            add(keepActive)
            if (!resolvedPrevious.isNullOrBlank()) add(resolvedPrevious)
        }

        entries.forEach { entry ->
            // Never delete a sibling install's live in-flight staging directory: a
            // concurrent ensureInstalled (GUI tier switch racing session start) prunes
            // everything not in {active, previous} — including the other thread's
            // .staging.<pid>.<tid> extraction dir, making it fail spuriously. A staging
            // dir is protected only while FRESH: one abandoned by a crashed install
            // (no bytes written for 30+ minutes) is a permanent guest-side leak, so it
            // IS reclaimed once aged out.
            if (entry.name !in keepNames && !entry.name.contains(".staging")) {
                EntropicContracts.deleteTreeSafely(entry, context.filesDir)
            } else if (entry.name !in keepNames && entry.name.contains(".staging")) {
                // Stale-abandoned gate: a dir mtime alone only reflects direct-child
                // mutations — a slow live extraction (children created early, bytes
                // flowing for 30+ min below them) measured as idle and got deleted
                // mid-extract. Freshness therefore scans the whole (small) tree for ANY
                // recently-touched entry and short-circuits on the first hit.
                val stale = runCatching { isTreeIdleForMoreThan(entry, 30L * 60L * 1000L) }.getOrDefault(false)
                if (stale) {
                    EntropicContracts.deleteTreeSafely(entry, context.filesDir)
                }
            }
        }
    }

    /**
     * True when nothing under [root] has been modified within [thresholdMs]. Short-circuits
     * false (fresh) on the first recently-touched entry; bounded walk (an oversized tree is
     * conservatively treated as fresh rather than scanning unbounded).
     */
    private fun isTreeIdleForMoreThan(root: File, thresholdMs: Long, maxEntries: Int = 4096): Boolean {
        val freshBefore = System.currentTimeMillis() - thresholdMs
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            visited++
            if (visited > maxEntries) return false
            if (cur.lastModified() > freshBefore) return false
            val kids = runCatching { cur.listFiles()?.toList() }.getOrNull() ?: continue
            for (k in kids) stack.addLast(k)
        }
        return true
    }

    private fun ensureRealSubdir(root: File, vararg segments: String): File? {
        var cur = root
        for (seg in segments) {
            cur = File(cur, seg)
            val st = runCatching { Os.lstat(cur.absolutePath) }.getOrNull()
            if (st == null) {
                if (!cur.mkdirs()) return null
                val created = runCatching { Os.lstat(cur.absolutePath) }.getOrNull() ?: return null
                if (OsConstants.S_ISLNK(created.st_mode) || !OsConstants.S_ISDIR(created.st_mode)) return null
            } else {
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) return null
            }
        }
        return cur
    }

    private fun acquireVerifiedAssetArchive(expectedShaFull: String, versionSha: String): File? = synchronized(archiveLock) {
        val cacheDir = File(context.cacheDir, "datum_overlay").apply { mkdirs() }
        val target = File(cacheDir, "datum-overlay-$versionSha.tar.gz")
        if (target.isFile && sha256File(target) == expectedShaFull) {
            return@synchronized target
        }
        val tmp = File(cacheDir, "datum-overlay-$versionSha.tmp.${Process.myPid()}.${Thread.currentThread().id}")
        runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            context.assets.open(ASSET_OVERLAY_TAR_GZ).use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            if (actual != expectedShaFull) {
                tmp.delete()
                return@runCatching null
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            // Remove older cached overlay archives
            cacheDir.listFiles()?.forEach { f ->
                if (f.name != target.name && f.name.startsWith("datum-overlay-")) {
                    runCatching { f.delete() }
                }
            }
            target
        }.getOrElse {
            runCatching { tmp.delete() }
            null
        }
    }

    private fun runBsdtarExtract(archive: File, destDir: File, onLog: (String) -> Unit): Int {
        val cmd = listOf(
            bsdtarBin.absolutePath,
            "--no-same-owner",
            "--no-same-permissions",
            "-xf",
            archive.absolutePath,
            "-C",
            destDir.absolutePath
        )
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { if (it.isNotBlank()) onLog("[DATUM] $it") }
        }
        return proc.waitFor()
    }

    private fun sha256File(file: File): String? = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    companion object {
        const val ASSET_OVERLAY_TAR_GZ = "datum-overlay.tar.gz"
        const val ASSET_OVERLAY_SHA256 = "datum-overlay.sha256"
        const val ASSET_THEME_SYNC_SCRIPT = "scripts/entropic-theme-sync.sh"
        const val READY_MARKER = ".datum_ready"

        private val archiveLock = Any()

        @Volatile
        private var cachedExpectedSha256: String? = null

        fun readExpectedAssetSha256(context: Context): String? {
            cachedExpectedSha256?.let { return it }
            val parsed = runCatching {
                context.assets.open(ASSET_OVERLAY_SHA256).bufferedReader().use { it.readText() }
                    .trim()
                    .split(Regex("\\s+"))
                    .firstOrNull()
                    ?.lowercase()
            }.getOrNull()
            val valid = parsed?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            if (valid != null) {
                cachedExpectedSha256 = valid
            }
            return valid
        }

        /** Stage managed POSIX theme-sync script into the container's `/tmp/entropic` bind dir. */
        fun stageThemeSyncScript(context: Context, runtimeDir: File): File? = runCatching {
            val out = File(runtimeDir, "entropic-theme-sync.sh")
            context.assets.open(ASSET_THEME_SYNC_SCRIPT).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(out.absolutePath, 0x1ED)
            out
        }.getOrNull()
    }
}
