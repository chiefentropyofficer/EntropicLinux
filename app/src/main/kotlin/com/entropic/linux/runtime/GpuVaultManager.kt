package com.entropic.linux.runtime

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File

data class VaultInstallResult(
    val success: Boolean,
    val vaultId: String,
    val abiKey: String,
    val tag: String,
    val icdCount: Int,
    val summary: String
)

class GpuVaultManager(
    private val context: Context,
    private val bsdtarBin: File
) {
    private val vaultsRoot: File
        get() = File(context.filesDir, "gpu_vault").apply { mkdirs() }

    fun vaultDir(abiKey: String, vaultId: String): File =
        File(File(vaultsRoot, abiKey), vaultId)

    private fun readyMarker(abiKey: String, vaultId: String): File =
        File(vaultDir(abiKey, vaultId), MARKER_FILE)

    fun isVaultReady(abiKey: String, vaultId: String): Boolean {
        val marker = readyMarker(abiKey, vaultId)
        return marker.isFile && marker.length() > 2L
    }

    fun getVaultTag(abiKey: String, vaultId: String): String? {
        val marker = readyMarker(abiKey, vaultId)
        if (!marker.isFile) return null
        return runCatching {
            JSONObject(marker.readText()).optString("tag").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun removeVault(abiKey: String, vaultId: String): Boolean {
        val dir = vaultDir(abiKey, vaultId)
        return com.entropic.linux.EntropicContracts.deleteTreeSafely(dir, context.filesDir)
    }

    fun installVaultFromArchive(
        abiKey: String,
        vaultId: String,
        tag: String,
        baseArchive: File,
        overlayArchive: File? = null,
        onLog: (String) -> Unit
    ): VaultInstallResult {
        if (!bsdtarBin.isFile || !bsdtarBin.canExecute()) {
            val msg = "libbsdtar.so missing or non-executable; cannot extract $vaultId vault."
            onLog("[VAULT:ERR] $msg")
            return VaultInstallResult(false, vaultId, abiKey, tag, 0, msg)
        }
        if (!baseArchive.isFile) {
            val msg = "Driver archive missing: ${baseArchive.absolutePath}"
            onLog("[VAULT:ERR] $msg")
            return VaultInstallResult(false, vaultId, abiKey, tag, 0, msg)
        }

        val abiDir = File(vaultsRoot, abiKey).apply { mkdirs() }
        val staging = File(abiDir, "$vaultId.staging")
        val target = File(abiDir, vaultId)
        val backup = File(abiDir, "$vaultId.old")

        com.entropic.linux.EntropicContracts.deleteTreeSafely(staging, context.filesDir)
        staging.mkdirs()

        onLog("[VAULT:$vaultId] Extracting ${baseArchive.name} into isolated staging...")
        val baseCode = runBsdtarExtract(baseArchive, staging, onLog)
        if (baseCode != 0) {
            com.entropic.linux.EntropicContracts.deleteTreeSafely(staging, context.filesDir)
            val msg = "libbsdtar.so failed extracting ${baseArchive.name} (exit=$baseCode)"
            onLog("[VAULT:ERR] $msg")
            return VaultInstallResult(false, vaultId, abiKey, tag, 0, msg)
        }

        var appliedOverlayName = ""
        if (overlayArchive != null && overlayArchive.isFile) {
            onLog("[VAULT:$vaultId] Layering overlay ${overlayArchive.name} inside isolated vault...")
            val overlayCode = runBsdtarExtract(overlayArchive, staging, onLog)
            if (overlayCode != 0) {
                onLog("[VAULT:WARN] Overlay ${overlayArchive.name} failed (exit=$overlayCode); continuing with base archive.")
            } else {
                appliedOverlayName = overlayArchive.name
            }
        }

        val sanitizedIcds = sanitizeJsonManifests(staging, onLog)
        val hasDriOrLib = File(staging, "usr/lib/aarch64-linux-gnu").isDirectory ||
            File(staging, "usr/lib").isDirectory

        if (sanitizedIcds == 0 && !hasDriOrLib) {
            com.entropic.linux.EntropicContracts.deleteTreeSafely(staging, context.filesDir)
            val msg = "Vault rejected: no usable Vulkan ICDs or driver libs found inside ${baseArchive.name}."
            onLog("[VAULT:ERR] $msg")
            return VaultInstallResult(false, vaultId, abiKey, tag, 0, msg)
        }

        val markerObj = JSONObject().apply {
            put("vault_id", vaultId)
            put("abi_key", abiKey)
            put("tag", tag)
            put("base_archive", baseArchive.name)
            put("overlay_archive", appliedOverlayName)
            put("icd_count", sanitizedIcds)
            put("sanitized", true)
            put("installed_at_ms", System.currentTimeMillis())
        }
        File(staging, MARKER_FILE).writeText(markerObj.toString(2))

        com.entropic.linux.EntropicContracts.deleteTreeSafely(backup, context.filesDir)
        if (target.exists() && !target.renameTo(backup)) {
            com.entropic.linux.EntropicContracts.deleteTreeSafely(staging, context.filesDir)
            val msg = "Could not swap previous $vaultId vault aside."
            onLog("[VAULT:ERR] $msg")
            return VaultInstallResult(false, vaultId, abiKey, tag, 0, msg)
        }
        if (!staging.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            com.entropic.linux.EntropicContracts.deleteTreeSafely(staging, context.filesDir)
            val msg = "Atomic rename failed for $vaultId vault."
            onLog("[VAULT:ERR] $msg")
            return VaultInstallResult(false, vaultId, abiKey, tag, 0, msg)
        }
        com.entropic.linux.EntropicContracts.deleteTreeSafely(backup, context.filesDir)

        // PRoot binds are always read-write, so the "read-only vault" guarantee is enforced
        // on the HOST filesystem instead: strip every write bit from the sealed tree. A
        // guest process (which runs as this app's uid, i.e. the file owner) then cannot
        // corrupt the driver pack shared with every other distro on the same ABI key.
        // deleteTreeSafely()/re-install both re-grant owner-write, so updates still work.
        runCatching { setTreeReadOnly(target) }
            .onFailure { onLog("[VAULT:WARN] Could not fully seal $vaultId read-only: ${it.message}") }

        val summary = "Vault '$vaultId' ($abiKey, tag=$tag) ready — $sanitizedIcds ICD manifest(s) sanitized."
        onLog("[VAULT:OK] $summary")
        return VaultInstallResult(true, vaultId, abiKey, tag, sanitizedIcds, summary)
    }

    /**
     * Strips ALL write bits (mode & ~0o222) from every file and directory under [root],
     * no-following symlinks (they are left as-is — unlinking them needs only the parent
     * dir's write bit, which deleteTreeSafely restores before deleting).
     */
    private fun setTreeReadOnly(root: File) {
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val st = runCatching { Os.lstat(cur.absolutePath) }.getOrNull() ?: continue
            if (android.system.OsConstants.S_ISLNK(st.st_mode)) continue
            if ((st.st_mode and 0o222) != 0) {
                // Strip exactly the write bits (mode & ~0o222 == mode & 0o555 inside 0o777).
                runCatching { Os.chmod(cur.absolutePath, (st.st_mode and 0o777) and 0o555) }
            }
            if (android.system.OsConstants.S_ISDIR(st.st_mode)) {
                cur.listFiles()?.forEach { stack.addLast(it) }
            }
        }
    }

    fun findIcdJsonPath(abiKey: String, vaultId: String, preferredTokens: List<String>): String? {
        val icdDir = File(vaultDir(abiKey, vaultId), "usr/share/vulkan/icd.d")
        val files = icdDir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) }
            ?.sortedBy { it.name } ?: return null
        if (files.isEmpty()) return null

        val match = files.firstOrNull { f ->
            preferredTokens.any { token -> f.name.contains(token, ignoreCase = true) }
        } ?: files.first()

        return "$GUEST_MOUNT_PATH/usr/share/vulkan/icd.d/${match.name}"
    }

    fun buildGuestLibPaths(abiKey: String, vaultId: String): Pair<String, String> {
        val dir = vaultDir(abiKey, vaultId)
        val libDirs = mutableListOf<String>()
        val driDirs = mutableListOf<String>()

        val multiarch = File(dir, "usr/lib/aarch64-linux-gnu")
        if (multiarch.isDirectory) {
            libDirs += "$GUEST_MOUNT_PATH/usr/lib/aarch64-linux-gnu"
            val dri = File(multiarch, "dri")
            if (dri.isDirectory) {
                driDirs += "$GUEST_MOUNT_PATH/usr/lib/aarch64-linux-gnu/dri"
                libDirs += "$GUEST_MOUNT_PATH/usr/lib/aarch64-linux-gnu/dri"
            }
        }
        val flatLib = File(dir, "usr/lib")
        if (flatLib.isDirectory) {
            libDirs += "$GUEST_MOUNT_PATH/usr/lib"
            val dri = File(flatLib, "dri")
            if (dri.isDirectory) {
                driDirs += "$GUEST_MOUNT_PATH/usr/lib/dri"
                libDirs += "$GUEST_MOUNT_PATH/usr/lib/dri"
            }
        }
        return libDirs.joinToString(":") to driDirs.joinToString(":")
    }

    private fun sanitizeJsonManifests(staging: File, onLog: (String) -> Unit): Int {
        var validCount = 0
        // Khronos EGL vendor manifests use "ICD" (every manifest this app generates does; see
        // RenderForensicsRunner/EliminationChamber) — only some external packs ship lowercase
        // "icd". Accept either so EGL vendor JSONs get the vault-local library_path rewrite too.
        val relativeDirs = listOf(
            "usr/share/vulkan/icd.d" to listOf("ICD"),
            "usr/share/glvnd/egl_vendor.d" to listOf("ICD", "icd")
        )

        for ((relDir, sectionKeys) in relativeDirs) {
            val dir = File(staging, relDir)
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) } ?: continue
            val countsAsVulkanIcd = (relDir == "usr/share/vulkan/icd.d")
            for (jsonFile in files) {
                runCatching {
                    val root = JSONObject(jsonFile.readText())
                    val matched = sectionKeys.firstNotNullOfOrNull { key ->
                        root.optJSONObject(key)?.let { key to it }
                    } ?: return@runCatching
                    val jsonSection = matched.first
                    val section = matched.second
                    val rawPath = section.optString("library_path").trim()
                    if (rawPath.isBlank()) return@runCatching

                    val rewritten = resolveVaultLibraryPath(staging, rawPath)
                    if (rewritten != null) {
                        section.put("library_path", rewritten)
                        root.put(jsonSection, section)
                        jsonFile.writeText(root.toString(2))
                        if (countsAsVulkanIcd) validCount++
                        onLog("[VAULT] Sanitized ${jsonFile.name} -> $rewritten")
                    } else {
                        onLog("[VAULT:WARN] Unresolved library_path '$rawPath' in ${jsonFile.name}")
                    }
                }.onFailure { err ->
                    onLog("[VAULT:WARN] Failed parsing ${jsonFile.name}: ${err.message}")
                }
            }
        }
        return validCount
    }

    private fun resolveVaultLibraryPath(staging: File, rawPath: String): String? {
        if (rawPath.startsWith("$GUEST_MOUNT_PATH/")) {
            val rel = rawPath.removePrefix("$GUEST_MOUNT_PATH/")
            return if (existsOrSymlink(File(staging, rel))) rawPath else null
        }

        val normalized = rawPath.removePrefix("./").trimStart('/')
        if (rawPath.startsWith("/") && existsOrSymlink(File(staging, normalized))) {
            return "$GUEST_MOUNT_PATH/$normalized"
        }

        val searchDirs = listOf("usr/lib/aarch64-linux-gnu", "usr/lib")
        for (sub in searchDirs) {
            val candidate = File(staging, "$sub/$normalized")
            if (existsOrSymlink(candidate)) {
                return "$GUEST_MOUNT_PATH/$sub/$normalized"
            }
        }
        return null
    }

    private fun existsOrSymlink(file: File): Boolean = runCatching {
        Os.lstat(file.absolutePath) != null
    }.getOrDefault(false)

    private fun runBsdtarExtract(archive: File, destDir: File, onLog: (String) -> Unit): Int {
        val cmd = listOf(
            bsdtarBin.absolutePath,
            "--no-same-owner",
            "--no-same-permissions",
            "--exclude=dev/*",
            "-xf",
            archive.absolutePath,
            "-C",
            destDir.absolutePath
        )
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { if (it.isNotBlank()) onLog("[VAULT] $it") }
        }
        return proc.waitFor()
    }

    companion object {
        const val GUEST_MOUNT_PATH = "/opt/entropic/gpu"
        const val MARKER_FILE = ".vault_ready"
    }
}
