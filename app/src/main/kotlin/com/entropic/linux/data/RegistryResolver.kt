package com.entropic.linux.data

import android.content.Context
import com.entropic.linux.EntropicContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class MesaReleaseInfo(
    val tag: String,
    val assetName: String,
    val downloadUrl: String,
    val channel: String
)

class RegistryResolver(
    private val context: Context,
    private val catalog: DistroCatalog,
    private val prefs: PrefsStore
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun refreshRemoteRegistry(onLog: (String) -> Unit = {}): Result<String> = withContext(Dispatchers.IO) {
        val global = prefs.getGlobalSettings()
        val url = global.customRegistryUrl.takeIf { it.isNotBlank() } ?: DEFAULT_REGISTRY_URL
        onLog("[RESOLVER] Checking remote registry override: $url")

        runCatching {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
            if (global.remoteRegistryEtag.isNotBlank()) {
                reqBuilder.header("If-None-Match", global.remoteRegistryEtag)
            }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                when (resp.code) {
                    304 -> {
                        onLog("[RESOLVER] Remote registry unchanged (HTTP 304)")
                        "Registry already up to date"
                    }
                    in 200..299 -> {
                        val body = resp.body?.string().orEmpty()
                        val parsed = DistroCatalog.parseRegistryJson(body, "remote-override")
                        require(parsed.distros.isNotEmpty()) { "Remote registry contains 0 distros" }

                        val target = File(EntropicContracts.configDir(context), EntropicContracts.FILE_REMOTE_REGISTRY)
                        target.writeText(body)

                        val newEtag = resp.header("ETag").orEmpty()
                        prefs.updateGlobalSettings { it.copy(remoteRegistryEtag = newEtag) }
                        onLog("[RESOLVER] Updated remote registry (${parsed.distros.size} distros)")
                        "Updated (${parsed.distros.size} distros)"
                    }
                    else -> error("HTTP ${resp.code} fetching remote registry")
                }
            }
        }
    }

    suspend fun resolveArtifacts(
        distro: DistroDefinition,
        config: DistroRuntimeConfig,
        onLog: (String) -> Unit = {}
    ): Result<ResolvedArtifacts> = withContext(Dispatchers.IO) {
        runCatching {
            val registry = catalog.loadRegistry()
            val rootfsResolution = resolveRootfs(distro, config, registry, onLog)

            val allReleases = runCatching { fetchAllDriverReleasesSync() }
                .onFailure { onLog("[RESOLVER:WARN] GitHub driver release query failed: ${it.message}") }
                .getOrDefault(emptyList())

            val kgslHit = resolveVaultArtifact(
                distro = distro,
                localPath = config.localMesaPath,
                directUrl = distro.directMesaUrl,
                targetTag = config.mesaPinnedTag.ifBlank { registry.mesaPinnedTag },
                channel = CHANNEL_KGSL,
                releases = allReleases,
                onLog = onLog
            )

            val turnipHit = if (config.localMesaPath.isBlank() && distro.directMesaUrl.isNullOrBlank()) {
                matchReleaseForAbi(allReleases, CHANNEL_TURNIP, distro.mesaAbiKey, "latest")
                    ?.also { onLog("[RESOLVER] Optional Turnip overlay matched: ${it.tag} (${it.assetName})") }
            } else null

            val panvkHit = resolveVaultArtifact(
                distro = distro,
                localPath = config.localPanvkPath,
                directUrl = distro.directPanvkUrl,
                targetTag = "latest",
                channel = CHANNEL_PANVK,
                releases = allReleases,
                onLog = onLog
            )

            ResolvedArtifacts(
                distroId = distro.id,
                rootfsUrl = rootfsResolution.urlOrPath,
                rootfsSha256 = rootfsResolution.sha256,
                rootfsIsLocalFile = rootfsResolution.isLocal,
                rootfsSourceLabel = rootfsResolution.sourceLabel,
                mesaUrl = kgslHit?.urlOrPath,
                mesaTag = kgslHit?.tag,
                mesaAssetName = kgslHit?.assetName,
                mesaIsLocalFile = kgslHit?.isLocal ?: false,
                turnipUrl = turnipHit?.downloadUrl,
                turnipTag = turnipHit?.tag,
                turnipAssetName = turnipHit?.assetName,
                panvkUrl = panvkHit?.urlOrPath,
                panvkTag = panvkHit?.tag,
                panvkAssetName = panvkHit?.assetName,
                panvkIsLocalFile = panvkHit?.isLocal ?: false
            )
        }
    }

    suspend fun resolveDriverVaultOnly(
        distro: DistroDefinition,
        config: DistroRuntimeConfig,
        channel: String,
        onLog: (String) -> Unit = {}
    ): Result<MesaReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val releases = fetchAllDriverReleasesSync()
            val pin = if (channel == CHANNEL_KGSL) config.mesaPinnedTag.ifBlank { "latest" } else "latest"
            val hit = matchReleaseForAbi(releases, channel, distro.mesaAbiKey, pin)
            if (hit != null) {
                onLog("[RESOLVER] Matched $channel vault: ${hit.tag} (${hit.assetName})")
            } else {
                val seenTags = releases.map { it.tag }.distinct().take(6).joinToString(", ")
                onLog("[RESOLVER:WARN] No $channel arm64 asset matched '${distro.mesaAbiKey}'. Seen tags: $seenTags")
            }
            hit
        }
    }

    suspend fun listAvailableMesaReleases(mesaAbiKey: String): Result<List<MesaReleaseInfo>> =
        withContext(Dispatchers.IO) {
            runCatching {
                fetchAllDriverReleasesSync().filter {
                    it.channel == CHANNEL_KGSL && matchesAbiArm64(it.assetName, mesaAbiKey)
                }
            }
        }

    suspend fun listAvailablePanvkReleases(mesaAbiKey: String): Result<List<MesaReleaseInfo>> =
        withContext(Dispatchers.IO) {
            runCatching {
                fetchAllDriverReleasesSync().filter {
                    it.channel == CHANNEL_PANVK && matchesAbiArm64(it.assetName, mesaAbiKey)
                }
            }
        }

    private data class RootfsHit(
        val urlOrPath: String,
        val sha256: String?,
        val isLocal: Boolean,
        val sourceLabel: String
    )

    private data class DriverHit(
        val urlOrPath: String,
        val tag: String,
        val assetName: String,
        val isLocal: Boolean
    )

    private fun resolveRootfs(
        distro: DistroDefinition,
        config: DistroRuntimeConfig,
        registry: RegistryPayload,
        onLog: (String) -> Unit
    ): RootfsHit {
        if (config.localRootfsPath.isNotBlank()) {
            val localFile = File(config.localRootfsPath)
            if (localFile.isFile && localFile.canRead()) {
                onLog("[RESOLVER] Tier 3 local rootfs active: ${localFile.name}")
                return RootfsHit(localFile.absolutePath, null, true, "local-file")
            } else {
                onLog("[RESOLVER:WARN] Configured local rootfs missing (${config.localRootfsPath}); falling back online.")
            }
        }

        if (!distro.directRootfsUrl.isNullOrBlank()) {
            if (distro.directRootfsUrl == "chimera://latest") {
                val chimeraBase = "https://repo.chimera-linux.org/live/latest/"
                onLog("[RESOLVER] Querying official Chimera Linux ARM64 rootfs index: $chimeraBase")
                val resolved = runCatching {
                    val cReq = Request.Builder().url(chimeraBase).header("User-Agent", USER_AGENT).build()
                    http.newCall(cReq).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val html = resp.body?.string().orEmpty()
                        val m = Regex("href=\"(chimera-linux-aarch64-ROOTFS-[^\"]+-bootstrap\\.tar\\.gz)\"").find(html)
                            ?: Regex("href=\"(chimera-linux-aarch64-ROOTFS-[^\"]+\\.tar\\.gz)\"").find(html)
                            ?: error("No aarch64 ROOTFS tarball found in Chimera index")
                        val fileName = m.groupValues[1]
                        val sha = fetchSha256FromSums("${chimeraBase}sha256sums.txt", fileName)
                        RootfsHit("$chimeraBase$fileName", sha, false, "chimera-live:$fileName")
                    }
                }.getOrNull()
                if (resolved != null) {
                    onLog("[RESOLVER] Locked Chimera ARM64 rootfs -> ${resolved.urlOrPath}")
                    return resolved
                }
                onLog("[RESOLVER:WARN] Chimera index unreachable; falling back to LXC product '${distro.lxcProductKey}'.")
            } else {
                onLog("[RESOLVER] Tier 2 direct registry URL active for ${distro.id}")
                return RootfsHit(distro.directRootfsUrl, distro.directRootfsSha256, false, "registry-direct")
            }
        }

        val indexUrl = "${registry.lxcBaseUrl}/streams/v1/images.json"
        onLog("[RESOLVER] Tier 1 querying LXC Simplestreams index for '${distro.lxcProductKey}'...")

        val req = Request.Builder()
            .url(indexUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("LXC Simplestreams returned HTTP ${resp.code}. Import a local rootfs tarball in Settings or refresh the registry.")
            }
            val body = resp.body?.string() ?: error("Empty response from LXC Simplestreams")
            val root = JSONObject(body)
            val products = root.optJSONObject("products") ?: error("Malformed images.json: missing 'products'")
            var matchedKey = distro.lxcProductKey
            var product = products.optJSONObject(matchedKey)
            if (product == null) {
                val parts = distro.lxcProductKey.split(':')
                val osPrefix = parts.getOrNull(0).orEmpty()
                val wantVariant = parts.getOrNull(3).orEmpty().ifBlank { "default" }
                if (osPrefix.isNotBlank()) {
                    val allKeys = buildList {
                        val it = products.keys()
                        while (it.hasNext()) add(it.next())
                    }
                    val exactVariantMatches = allKeys.filter {
                        it.startsWith("$osPrefix:") && it.endsWith(":arm64:$wantVariant")
                    }.sortedDescending()
                    val anyArm64Matches = allKeys.filter {
                        it.startsWith("$osPrefix:") && it.contains(":arm64:")
                    }.sortedDescending()
                    val fallbackKey = exactVariantMatches.firstOrNull() ?: anyArm64Matches.firstOrNull()
                    if (fallbackKey != null) {
                        matchedKey = fallbackKey
                        product = products.optJSONObject(fallbackKey)
                        onLog("[RESOLVER] Upstream LXC rollover: '${distro.lxcProductKey}' -> auto-matched '$fallbackKey'")
                    }
                }
            }
            if (product == null) {
                error("Product '${distro.lxcProductKey}' not found in live LXC index. Refresh remote registry or import local rootfs.")
            }

            val versions = product.optJSONObject("versions")
                ?: error("No published versions for '$matchedKey'")

            val sortedVersionKeys = buildList {
                val keys = versions.keys()
                while (keys.hasNext()) add(keys.next())
            }.sortedDescending()

            for (verKey in sortedVersionKeys) {
                val verObj = versions.optJSONObject(verKey) ?: continue
                val items = verObj.optJSONObject("items") ?: continue

                val directItem = items.optJSONObject("root.tar.xz")
                    ?: items.optJSONObject("rootfs.tar.xz")
                    ?: items.optJSONObject("rootfs.tar.gz")
                if (directItem != null) {
                    val relPath = directItem.optString("path").trimStart('/')
                    if (relPath.isNotBlank()) {
                        val sha256 = directItem.optString("sha256").takeIf { it.length == 64 }
                        val fullUrl = "${registry.lxcBaseUrl}/$relPath"
                        onLog("[RESOLVER] Locked LXC build $verKey -> $fullUrl")
                        return RootfsHit(fullUrl, sha256, false, "lxc-live:$verKey")
                    }
                }

                val siblingPath = findSiblingArtifactPath(items) ?: continue
                val dirPath = siblingPath.substringBeforeLast('/', "")
                if (dirPath.isBlank()) continue

                val candidateUrl = "${registry.lxcBaseUrl}/$dirPath/rootfs.tar.xz"
                val sha256 = fetchSha256FromSums("${registry.lxcBaseUrl}/$dirPath/SHA256SUMS", "rootfs.tar.xz")

                if (sha256 != null || headExists(candidateUrl)) {
                    onLog("[RESOLVER] Locked LXC build $verKey -> $candidateUrl (sha256=${sha256?.take(12) ?: "unlisted"})")
                    return RootfsHit(candidateUrl, sha256, false, "lxc-live:$verKey")
                }
            }
            error("No reachable rootfs.tar.xz archive found across ${sortedVersionKeys.size} LXC versions for ${distro.lxcProductKey}")
        }
    }

    private fun resolveVaultArtifact(
        distro: DistroDefinition,
        localPath: String,
        directUrl: String?,
        targetTag: String,
        channel: String,
        releases: List<MesaReleaseInfo>,
        onLog: (String) -> Unit
    ): DriverHit? {
        if (localPath.isNotBlank()) {
            val localFile = File(localPath)
            if (localFile.isFile && localFile.canRead()) {
                onLog("[RESOLVER] Tier 3 local $channel archive active: ${localFile.name}")
                return DriverHit(localFile.absolutePath, "local", localFile.name, true)
            }
        }
        if (!directUrl.isNullOrBlank()) {
            val name = directUrl.substringAfterLast('/')
            onLog("[RESOLVER] Tier 2 direct $channel archive active: $name")
            return DriverHit(directUrl, "registry-direct", name, false)
        }
        val chosen = matchReleaseForAbi(releases, channel, distro.mesaAbiKey, targetTag)
        return if (chosen != null) {
            onLog("[RESOLVER] Matched $channel vault ${chosen.tag} (${chosen.assetName})")
            DriverHit(chosen.downloadUrl, chosen.tag, chosen.assetName, false)
        } else {
            onLog("[RESOLVER:WARN] No $channel arm64 archive matched ABI '${distro.mesaAbiKey}'.")
            null
        }
    }

    private fun matchReleaseForAbi(
        releases: List<MesaReleaseInfo>,
        channel: String,
        mesaAbiKey: String,
        targetTag: String
    ): MesaReleaseInfo? {
        val candidates = releases.filter {
            it.channel == channel && matchesAbiArm64(it.assetName, mesaAbiKey)
        }
        if (candidates.isEmpty()) return null
        return if (targetTag.equals("latest", ignoreCase = true)) {
            candidates.first()
        } else {
            candidates.firstOrNull { it.tag.equals(targetTag, ignoreCase = true) } ?: candidates.first()
        }
    }

    private fun matchesAbiArm64(assetName: String, mesaAbiKey: String): Boolean {
        val lower = assetName.lowercase()
        if (lower.contains("amd64") || lower.contains("x86_64") || lower.contains("i386")) return false
        return lower.contains(mesaAbiKey.lowercase())
    }

    private fun classifyChannel(tag: String): String {
        val lower = tag.lowercase()
        return when {
            lower.startsWith("panvk") -> CHANNEL_PANVK
            lower.startsWith("turnip") -> CHANNEL_TURNIP
            else -> CHANNEL_KGSL
        }
    }

    private fun fetchAllDriverReleasesSync(): List<MesaReleaseInfo> {
        val req = Request.Builder()
            .url("$MESA_RELEASES_API?per_page=30")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/vnd.github+json")
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("GitHub Releases API returned HTTP ${resp.code}")
            val raw = resp.body?.string() ?: "[]"
            val arr = JSONArray(raw)
            val matches = mutableListOf<MesaReleaseInfo>()

            for (i in 0 until arr.length()) {
                val rel = arr.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false)) continue
                val tag = rel.optString("tag_name").ifBlank { continue }
                val channel = classifyChannel(tag)
                val assets = rel.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name")
                    val dlUrl = asset.optString("browser_download_url")
                    val lower = name.lowercase()
                    val isTar = lower.endsWith(".tar.gz") || lower.endsWith(".tar.xz")
                    val isNonArm = lower.contains("amd64") || lower.contains("x86_64") || lower.contains("i386")
                    if (isTar && !isNonArm && dlUrl.isNotBlank()) {
                        matches += MesaReleaseInfo(
                            tag = tag,
                            assetName = name,
                            downloadUrl = dlUrl,
                            channel = channel
                        )
                    }
                }
            }
            return matches
        }
    }

    private fun findSiblingArtifactPath(items: JSONObject): String? {
        val preferredKeys = listOf("incus.tar.xz", "squashfs", "rootfs.squashfs", "lxd.tar.xz")
        for (key in preferredKeys) {
            val path = items.optJSONObject(key)?.optString("path")?.trimStart('/')
            if (!path.isNullOrBlank()) return path
        }
        val allKeys = items.keys()
        while (allKeys.hasNext()) {
            val path = items.optJSONObject(allKeys.next())?.optString("path")?.trimStart('/')
            if (!path.isNullOrBlank()) return path
        }
        return null
    }

    private fun fetchSha256FromSums(sumsUrl: String, targetFile: String): String? = runCatching {
        val req = Request.Builder()
            .url(sumsUrl)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty()
            for (rawLine in body.lineSequence()) {
                val trimmed = rawLine.trim()
                val splitAt = trimmed.indexOfFirst { it == ' ' || it == '\t' }
                if (splitAt == 64) {
                    val hash = trimmed.substring(0, 64)
                    val filePart = trimmed.substring(splitAt)
                        .trim()
                        .removePrefix("*")
                        .removePrefix("./")
                    val hexOk = hash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                    if (hexOk && filePart == targetFile) {
                        return@use hash.lowercase()
                    }
                }
            }
            null
        }
    }.getOrNull()

    private fun headExists(url: String): Boolean = runCatching {
        val req = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp -> resp.isSuccessful }
    }.getOrDefault(false)

    companion object {
        const val CHANNEL_KGSL = "kgsl"
        const val CHANNEL_TURNIP = "turnip"
        const val CHANNEL_PANVK = "panvk"

        private const val USER_AGENT = "EntropicLinux/1.1 (Android; arm64-v8a)"
        private const val DEFAULT_REGISTRY_URL =
            "https://raw.githubusercontent.com/entropic-linux/registry/main/entropic-registry.json"
        private const val MESA_RELEASES_API =
            "https://api.github.com/repos/lfdevs/mesa-for-android-container/releases"
    }
}
