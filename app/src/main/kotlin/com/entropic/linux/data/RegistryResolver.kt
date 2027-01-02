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
    val channel: String,
    val sha256: String? = null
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
        val url = global.customRegistryUrl.trim().takeIf { it.isNotBlank() } ?: DEFAULT_REGISTRY_URL
        if (!url.startsWith("https://", ignoreCase = true)) {
            return@withContext Result.failure(IllegalArgumentException("Registry URL must use https://"))
        }
        onLog("[RESOLVER] Checking remote registry: $url")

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
                        // Reject registry payloads written for a different schema generation than
                        // this build understands. Newer (schema > supported) would hide distros;
                        // OLDER (schema < supported, e.g. the retired schema-3 22-distro catalog)
                        // would resurrect pruned distro ids whose hooks this build no longer ships —
                        // both keep the local registry instead.
                        val remoteSchema = runCatching { JSONObject(body).optInt("schema_version", 0) }.getOrDefault(0)
                        if (remoteSchema > SUPPORTED_REGISTRY_SCHEMA) {
                            error("Remote registry schema_version $remoteSchema > supported $SUPPORTED_REGISTRY_SCHEMA — update EntropicLinux to use this registry; local registry kept")
                        }
                        if (remoteSchema < DistroCatalog.MIN_REGISTRY_SCHEMA) {
                            error("Remote registry schema_version $remoteSchema < supported $SUPPORTED_REGISTRY_SCHEMA — remote catalog predates this build's distro set; local registry kept")
                        }
                        val parsed = DistroCatalog.parseRegistryJson(body, "remote-override")
                        require(parsed.distros.isNotEmpty()) { "Remote registry contains 0 distros" }

                        val target = File(EntropicContracts.configDir(context), EntropicContracts.FILE_REMOTE_REGISTRY)
                        // R7-26: persist the ETag ONLY when the body actually landed on disk.
                        // Previously the write's boolean result was discarded and the new ETag
                        // was saved unconditionally — a failed write (ENOSPC/EACCES/rename
                        // fallback) then made every later refresh send If-None-Match, get a
                        // 304, and report "already up to date" while the local registry was
                        // still the stale one. On failure we keep the old ETag (so the next
                        // refresh re-downloads) and surface the error loudly.
                        if (!EntropicContracts.writeTextAtomic(target, body)) {
                            error("Remote registry body could not be written to disk (${target.path}); keeping previous registry and ETag")
                        }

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

            if (!distro.gpuVaultSupported) {
                // A6: never resolve (let alone prompt to download) glibc driver vaults for
                // distros whose tier honestly cannot install them (musl guests, EL9 glibc).
                onLog("[RESOLVER] GPU vaults disabled for ${distro.id} (${distro.gpuVaultNote.ifBlank { "software tier" }}); skipping vault resolution.")
                return@runCatching ResolvedArtifacts(
                    distroId = distro.id,
                    rootfsUrl = rootfsResolution.urlOrPath,
                    rootfsSha256 = rootfsResolution.sha256,
                    rootfsIsLocalFile = rootfsResolution.isLocal,
                    rootfsSourceLabel = rootfsResolution.sourceLabel,
                    mesaUrl = null,
                    mesaTag = null,
                    mesaAssetName = null,
                    mesaIsLocalFile = false
                )
            }

            val allReleases = runCatching { fetchAllDriverReleasesSync() }
                .onFailure { onLog("[RESOLVER:WARN] GitHub driver release query failed: ${it.message}") }
                .getOrDefault(emptyList())

            val kgslHit = resolveVaultArtifact(
                distro = distro,
                localPath = config.localMesaPath,
                directUrl = distro.directMesaUrl,
                directSha256 = distro.directMesaSha256,
                targetTag = effectiveMesaPin(config.mesaPinnedTag, registry.mesaPinnedTag),
                channel = CHANNEL_KGSL,
                releases = allReleases,
                onLog = onLog
            )

            val turnipHit = if (config.localMesaPath.isBlank() && distro.directMesaUrl.isNullOrBlank()) {
                matchReleaseForAbi(allReleases, CHANNEL_TURNIP, distro.mesaAbiKey, "latest")
                    ?.also { onLog("[RESOLVER] Optional Turnip overlay matched: ${it.tag} (${it.assetName}, sha256=${it.sha256?.take(12) ?: "missing"})") }
            } else null

            val panvkHit = resolveVaultArtifact(
                distro = distro,
                localPath = config.localPanvkPath,
                directUrl = distro.directPanvkUrl,
                directSha256 = distro.directPanvkSha256,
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
                mesaSha256 = kgslHit?.sha256,
                turnipUrl = turnipHit?.downloadUrl,
                turnipTag = turnipHit?.tag,
                turnipAssetName = turnipHit?.assetName,
                turnipSha256 = turnipHit?.sha256,
                panvkUrl = panvkHit?.urlOrPath,
                panvkTag = panvkHit?.tag,
                panvkAssetName = panvkHit?.assetName,
                panvkIsLocalFile = panvkHit?.isLocal ?: false,
                panvkSha256 = panvkHit?.sha256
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
            if (!distro.gpuVaultSupported) {
                // A6: never offer a driver-pack download the deploy path would refuse to install.
                onLog("[RESOLVER] GPU vaults disabled for ${distro.id}; no $channel driver pack exists for this tier.")
                return@runCatching null
            }
            val releases = fetchAllDriverReleasesSync()
            // Registry pin applies here too (loaded fresh; the bundled/remote fallback is
            // the same source the deploy path uses).
            val registryPin = loadRegistryPin()
            val pin = if (channel == CHANNEL_KGSL) effectiveMesaPin(config.mesaPinnedTag, registryPin) else "latest"
            val hit = matchReleaseForAbi(releases, channel, distro.mesaAbiKey, pin)
            if (hit != null) {
                onLog("[RESOLVER] Matched $channel vault: ${hit.tag} (${hit.assetName}, sha256=${hit.sha256?.take(12) ?: "missing"})")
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
        val isLocal: Boolean,
        val sha256: String?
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
                            ?: error("Missing published SHA-256 for $fileName in Chimera sha256sums.txt")
                        RootfsHit("$chimeraBase$fileName", sha, false, "chimera-live:$fileName")
                    }
                }.getOrNull()
                if (resolved != null) {
                    onLog("[RESOLVER] Locked Chimera ARM64 rootfs -> ${resolved.urlOrPath} (sha256=${resolved.sha256?.take(12)})")
                    return resolved
                }
                onLog("[RESOLVER:WARN] Chimera verified index unreachable; failing the deploy instead of substituting a foreign base image.")
                // The old behavior fell through to the LXC product key ('alpine:edge') with
                // ENTROPIC_DISTRO_ID still 'chimera_arm64': floor-init then applied Chimera
                // package names (xserver-xorg-xvfb, musl-devel, ...) to an Alpine rootfs,
                // every stage silently failed, yet profile.conf was written and the deploy
                // reported success — a permanently unbootable distro. Fail the deploy loudly
                // instead; the user retries when the upstream is reachable.
                error("Chimera Linux verified rootfs index unreachable — deploy aborted (retry when online). No substitute base image is valid for chimera_arm64.")
            } else {
                require(distro.directRootfsUrl.startsWith("https://", ignoreCase = true)) {
                    "Direct rootfs URL must use https://"
                }
                val fileName = distro.directRootfsUrl.substringAfterLast('/')
                val sha = normalizeSha256(distro.directRootfsSha256)
                    ?: fetchSha256FromSums("${distro.directRootfsUrl}.sha256", fileName)
                    ?: fetchStandaloneSha256("${distro.directRootfsUrl}.sha256")
                onLog("[RESOLVER] Tier 2 direct registry URL active for ${distro.id} (sha256=${sha?.take(12) ?: "missing"})")
                return RootfsHit(distro.directRootfsUrl, sha, false, "registry-direct")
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
                    // R14 (audit F-16/KD-3): the old fallback picked the lexicographically
                    // LARGEST same-OS key — for debian: that is 'debian:sid' ('s' > 'f'), so
                    // when the pinned trixie key is eventually retired upstream, the
                    // "Debian 13" card (and parrot, which shares the key) would silently
                    // deploy a Debian SID rootfs, SHA-verified, flagged only by one log
                    // line. Never roll over onto unstable-class suites; prefer the
                    // smallest (oldest still-published stable) release of the same family.
                    val unstable = setOf("sid", "unstable", "testing", "experimental")
                    val isSafe = { k: String ->
                        val suite = k.split(':').getOrNull(1).orEmpty().lowercase()
                        suite !in unstable
                    }
                    val exactVariantMatches = allKeys.filter {
                        it.startsWith("$osPrefix:") && it.endsWith(":arm64:$wantVariant") && isSafe(it)
                    }.sorted()
                    val anyArm64Matches = allKeys.filter {
                        it.startsWith("$osPrefix:") && it.contains(":arm64:") && isSafe(it)
                    }.sorted()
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
                        val fileName = relPath.substringAfterLast('/')
                        val dirPath = relPath.substringBeforeLast('/', "")
                        val sha256 = normalizeSha256(directItem.optString("sha256"))
                            ?: if (dirPath.isNotBlank()) {
                                fetchSha256FromSums("${registry.lxcBaseUrl}/$dirPath/SHA256SUMS", fileName)
                            } else null
                        if (sha256 != null) {
                            val fullUrl = "${registry.lxcBaseUrl}/$relPath"
                            onLog("[RESOLVER] Locked LXC build $verKey -> $fullUrl (sha256=${sha256.take(12)})")
                            return RootfsHit(fullUrl, sha256, false, "lxc-live:$verKey")
                        }
                        onLog("[RESOLVER:WARN] Skipping LXC build $verKey: no published SHA-256 for $fileName.")
                    }
                }

                val siblingPath = findSiblingArtifactPath(items) ?: continue
                val dirPath = siblingPath.substringBeforeLast('/', "")
                if (dirPath.isBlank()) continue

                val candidateUrl = "${registry.lxcBaseUrl}/$dirPath/rootfs.tar.xz"
                val sha256 = fetchSha256FromSums("${registry.lxcBaseUrl}/$dirPath/SHA256SUMS", "rootfs.tar.xz")

                if (sha256 != null) {
                    onLog("[RESOLVER] Locked LXC build $verKey -> $candidateUrl (sha256=${sha256.take(12)})")
                    return RootfsHit(candidateUrl, sha256, false, "lxc-live:$verKey")
                }
            }
            error("No SHA-256-verified rootfs archive found across ${sortedVersionKeys.size} LXC versions for ${distro.lxcProductKey}")
        }
    }

    private fun resolveVaultArtifact(
        distro: DistroDefinition,
        localPath: String,
        directUrl: String?,
        directSha256: String?,
        targetTag: String,
        channel: String,
        releases: List<MesaReleaseInfo>,
        onLog: (String) -> Unit
    ): DriverHit? {
        if (localPath.isNotBlank()) {
            val localFile = File(localPath)
            if (localFile.isFile && localFile.canRead()) {
                onLog("[RESOLVER] Tier 3 local $channel archive active: ${localFile.name}")
                return DriverHit(localFile.absolutePath, "local", localFile.name, true, null)
            }
        }
        if (!directUrl.isNullOrBlank()) {
            if (!directUrl.startsWith("https://", ignoreCase = true)) {
                onLog("[RESOLVER:WARN] Rejected non-HTTPS direct $channel URL.")
                return null
            }
            val name = directUrl.substringAfterLast('/')
            val sha = normalizeSha256(directSha256)
                ?: fetchSha256FromSums("${directUrl}.sha256", name)
                ?: fetchStandaloneSha256("${directUrl}.sha256")
            onLog("[RESOLVER] Tier 2 direct $channel archive active: $name (sha256=${sha?.take(12) ?: "missing"})")
            return DriverHit(directUrl, "registry-direct", name, false, sha)
        }
        val chosen = matchReleaseForAbi(releases, channel, distro.mesaAbiKey, targetTag)
        return if (chosen != null) {
            onLog("[RESOLVER] Matched $channel vault ${chosen.tag} (${chosen.assetName}, sha256=${chosen.sha256?.take(12) ?: "missing"})")
            DriverHit(chosen.downloadUrl, chosen.tag, chosen.assetName, false, chosen.sha256)
        } else {
            onLog("[RESOLVER:WARN] No $channel arm64 archive matched ABI '${distro.mesaAbiKey}'.")
            null
        }
    }

    /**
     * Resolves the effective vault pin: an explicit user pin wins; "latest" (or blank) is
     * treated as NO user pin so the registry-level mesa_pinned_tag can finally take effect
     * (config.mesaPinnedTag defaults to the non-blank literal "latest", which previously
     * made the registry pin dead code on every resolution path).
     */
    private fun effectiveMesaPin(userPin: String, registryPin: String): String {
        val u = userPin.trim()
        if (u.isNotEmpty() && !u.equals("latest", ignoreCase = true)) return u
        val r = registryPin.trim()
        if (r.isNotEmpty() && !r.equals("latest", ignoreCase = true)) return r
        return "latest"
    }

    /** The registry-level pin for vault-only resolution (DistroCatalog caches the parse). */
    private fun loadRegistryPin(): String =
        runCatching { catalog.loadRegistry().mesaPinnedTag }.getOrDefault("latest")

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
            candidates.firstOrNull { it.tag.equals(targetTag, ignoreCase = true) }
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
        // Paginate: a single ?per_page=30 page silently hides every release older than
        // the newest 30 — a pinned mesa tag outside that window would be reported as
        // "not found" even though it exists upstream. Follow the GitHub Link rel="next"
        // header page by page (bounded at 10 pages / 300 releases).
        val all = mutableListOf<MesaReleaseInfo>()
        var nextUrl: String? = "$MESA_RELEASES_API?per_page=30&page=1"
        var pages = 0
        while (nextUrl != null && pages < 10) {
            val req = Request.Builder()
                .url(nextUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("GitHub Releases API returned HTTP ${resp.code}")
                all += parseReleasePageSync(resp.body?.string() ?: "[]")
                nextUrl = parseLinkNext(resp.headers("Link"))
            }
            pages++
        }
        return all
    }

    /** Extracts the rel="next" URL from a GitHub Link header list, if present. */
    private fun parseLinkNext(linkHeaderValues: List<String>): String? {
        val joined = linkHeaderValues.joinToString(", ")
        if (joined.isBlank()) return null
        for (part in joined.split(",")) {
            val seg = part.trim()
            if (seg.contains("""rel="next"""") || seg.contains("rel=next")) {
                val m = Regex("""<([^>]+)>""").find(seg) ?: continue
                return m.groupValues[1].takeIf { it.startsWith("https://", ignoreCase = true) }
            }
        }
        return null
    }

    private fun parseReleasePageSync(raw: String): List<MesaReleaseInfo> {
        return run {
            val arr = JSONArray(raw)
            val matches = mutableListOf<MesaReleaseInfo>()

            for (i in 0 until arr.length()) {
                val rel = arr.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false)) continue
                val tag = rel.optString("tag_name")
                if (tag.isBlank()) continue
                val channel = classifyChannel(tag)
                val assets = rel.optJSONArray("assets") ?: continue
                val sumsUrls = mutableListOf<String>()
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val n = asset.optString("name").lowercase()
                    val u = asset.optString("browser_download_url")
                    if (u.startsWith("https://", ignoreCase = true) &&
                        (n.contains("sha256") || n.endsWith(".sha256"))
                    ) {
                        sumsUrls += u
                    }
                }
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name")
                    val dlUrl = asset.optString("browser_download_url")
                    val lower = name.lowercase()
                    val isTar = lower.endsWith(".tar.gz") || lower.endsWith(".tar.xz")
                    val isNonArm = lower.contains("amd64") || lower.contains("x86_64") || lower.contains("i386")
                    if (isTar && !isNonArm && dlUrl.startsWith("https://", ignoreCase = true)) {
                        var sha = parseGitHubDigest(asset.optString("digest"))
                        if (sha == null && sumsUrls.isNotEmpty()) {
                            val perFileSums = sumsUrls.firstOrNull { it.endsWith("/$name.sha256", ignoreCase = true) }
                            sha = if (perFileSums != null) {
                                fetchSha256FromSums(perFileSums, name) ?: fetchStandaloneSha256(perFileSums)
                            } else {
                                sumsUrls.firstNotNullOfOrNull { fetchSha256FromSums(it, name) }
                            }
                        }
                        matches += MesaReleaseInfo(
                            tag = tag,
                            assetName = name,
                            downloadUrl = dlUrl,
                            channel = channel,
                            sha256 = sha
                        )
                    }
                }
            }
            matches
        }
    }


    private fun parseGitHubDigest(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val hex = if (trimmed.startsWith("sha256:", ignoreCase = true)) {
            trimmed.substringAfter(':')
        } else {
            trimmed
        }
        return normalizeSha256(hex)
    }

    private fun normalizeSha256(raw: String?): String? {
        val hex = raw?.trim()?.lowercase() ?: return null
        if (hex.length != 64) return null
        return if (hex.all { it in '0'..'9' || it in 'a'..'f' }) hex else null
    }

    private fun fetchStandaloneSha256(url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val firstToken = resp.body?.string()?.trim()?.split(Regex("\\s+"))?.firstOrNull()
            normalizeSha256(firstToken)
        }
    }.getOrNull()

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

    companion object {
        const val CHANNEL_KGSL = "kgsl"
        const val CHANNEL_TURNIP = "turnip"
        const val CHANNEL_PANVK = "panvk"

        private const val USER_AGENT = "EntropicLinux/1.0.0 (Android; arm64-v8a)"
        // Schema 4 = capability-tiered catalog (capability_tier / gpu_vault_supported /
        // gpu_vault_note / suite_capabilities). Schema-3 catalogs still parse (all new fields
        // are optional), but a schema-4 registry is never fed to a schema-3 build.
        private const val SUPPORTED_REGISTRY_SCHEMA = 4
        private const val DEFAULT_REGISTRY_URL =
            "https://raw.githubusercontent.com/chiefentropyofficer/EntropicLinux/main/app/src/main/assets/registry-fallback.json"
        private const val MESA_RELEASES_API =
            "https://api.github.com/repos/lfdevs/mesa-for-android-container/releases"
    }
}
