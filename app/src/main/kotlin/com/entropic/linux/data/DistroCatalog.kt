package com.entropic.linux.data

import android.content.Context
import com.entropic.linux.EntropicContracts
import com.entropic.linux.R
import org.json.JSONObject
import java.io.File

data class RegistryPayload(
    val schemaVersion: Int,
    val lxcBaseUrl: String,
    val mesaPinnedTag: String,
    val distros: List<DistroDefinition>,
    val sourceLabel: String
)

class DistroCatalog(private val context: Context) {

    // loadRegistry() is invoked through allDistros()/findById() on every UI refresh tick
    // (ConsoleActivity.refreshAllUi / LandingActivity.renderLaunchpad, ~1.5s DistroStateHub
    // polling), and re-reading + re-parsing the full registry JSON on the main thread each time
    // is wasted work. Cache keyed on the remote-override file stamp (mtime + length): the
    // bundled fallback is immutable, and any rewrite of the remote registry changes the stamp
    // and invalidates instantly. Cache fields are written together; the benign race only
    // costs a concurrent re-parse.
    private var cachedRegistry: RegistryPayload? = null
    private var cachedRegistryStamp: Long = Long.MIN_VALUE

    fun loadRegistry(): RegistryPayload {
        val remoteOverride = File(EntropicContracts.configDir(context), EntropicContracts.FILE_REMOTE_REGISTRY)
        val overrideUsable = remoteOverride.isFile && remoteOverride.length() > 32L
        val stamp = if (overrideUsable) remoteOverride.lastModified() * 31L + remoteOverride.length() else 0L
        if (stamp == cachedRegistryStamp) {
            return cachedRegistry ?: parseRegistryJson(bundledFallbackJson(), "bundled-fallback")
        }
        if (overrideUsable) {
            runCatching {
                val parsed = parseRegistryJson(remoteOverride.readText(), "remote-override")
                // R3: schema floor — a persisted override written by an OLDER app build
                // (schema 3, the retired 22-distro catalog) must never shadow the
                // bundled schema-4 catalog: it references distro ids whose hooks and
                // floor-init branches this build no longer ships, producing hollow
                // "successful" deploys. Ignore anything older than MIN_REGISTRY_SCHEMA.
                if (parsed.distros.isNotEmpty() && parsed.schemaVersion >= MIN_REGISTRY_SCHEMA) {
                    cachedRegistry = parsed
                    cachedRegistryStamp = stamp
                    return parsed
                }
            }
        }
        val bundled = parseRegistryJson(bundledFallbackJson(), "bundled-fallback")
        cachedRegistry = bundled
        cachedRegistryStamp = stamp
        return bundled
    }

    private fun bundledFallbackJson(): String =
        context.assets.open("registry-fallback.json")
            .bufferedReader()
            .use { it.readText() }

    fun allDistros(): List<DistroDefinition> = loadRegistry().distros

    fun visibleDistros(includeExpandable: Boolean): List<DistroDefinition> {
        val all = allDistros()
        return if (includeExpandable) all else all.filter { !it.isExperimentalTier }
    }

    fun findById(distroId: String): DistroDefinition? =
        allDistros().firstOrNull { it.id == distroId }

    companion object {
        /** Oldest registry schema this build will honor (for remote overrides AND
         *  the persisted remote_registry.json). Schema 3 = the retired 22-distro
         *  catalog whose pruned ids have no hooks in this build. */
        const val MIN_REGISTRY_SCHEMA = 4

        /** R8-4: distro ids become filesystem path segments (distros/<id>, nodes/<id>/tmp,
         *  icons/<id>.png) — only this charset is accepted so a hostile custom-registry id
         *  can never traverse. */
        private val SAFE_ID_PATTERN = Regex("^[a-z0-9_]{1,40}$")

        /**
         * R6: ids that have installed hydrant data (rootfs/nodes) but no catalog entry —
         * e.g. distros pruned by the capability-tier overhaul on app upgrade. The UI no
         * longer lists them, so without this they are invisible GBs with no uninstall path.
         */
        fun installedUncatalogedIds(context: Context, knownIds: Set<String>): List<String> {
            val dirs = runCatching { EntropicContracts.distrosDir(context).listFiles { f -> f.isDirectory } }.getOrNull()
            return dirs
                ?.mapNotNull { d ->
                    d.name.takeIf { it !in knownIds && !it.endsWith(".staging") }
                }
                .orEmpty()
        }

        fun parseRegistryJson(rawJson: String, sourceLabel: String): RegistryPayload {
            val root = JSONObject(rawJson)
            val schemaVersion = root.optInt("schema_version", 1)
            val rawLxcBaseUrl = root.optString("lxc_base_url", "https://images.linuxcontainers.org")
                .trim()
                .trimEnd('/')
            val lxcBaseUrl = if (rawLxcBaseUrl.startsWith("https://", ignoreCase = true)) {
                rawLxcBaseUrl
            } else {
                "https://images.linuxcontainers.org"
            }
            val mesaPinnedTag = root.optString("mesa_pinned_tag", "latest")
            val array = root.optJSONArray("distros")
            val list = mutableListOf<DistroDefinition>()
            // R14 (audit KD-7): a registry listing the same id twice produced two catalog
            // rows (and two provider rows) for ONE filesystem install; uninstall/wipe key
            // on id and would only clean once. Keep the first occurrence, skip the rest.
            val seenIds = HashSet<String>()

            if (array != null) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isEmpty()) continue
                    if (!seenIds.add(id)) continue
                    // R8-4: the id flows straight into File() path sinks (distroRootDir,
                    // nodeRuntimeDir, AliasManager.customIconFile) — a hostile custom
                    // registry id ("../evil") is traversal-capable, and the bundled
                    // registry's ids all match this charset. Every existing id is
                    // lowercase letters, digits, underscores; anything else is dropped.
                    if (!id.matches(SAFE_ID_PATTERN)) continue
                    list += DistroDefinition(
                        id = id,
                        displayName = obj.optString("display_name", id),
                        tier = DistroTier.fromWire(obj.optString("tier")),
                        lxcProductKey = obj.optString("lxc_product_key"),
                        mesaAbiKey = obj.optString("mesa_abi_key"),
                        defaultDe = DesktopFlavor.fromWire(obj.optString("default_de")),
                        aliasClass = obj.optString("alias_class"),
                        summary = obj.optString("summary"),
                        iconResId = resolveIconRes(id),
                        directRootfsUrl = obj.optString("direct_rootfs_url").takeIf { it.isNotBlank() },
                        directRootfsSha256 = obj.optString("direct_rootfs_sha256").takeIf { it.isNotBlank() },
                        directMesaUrl = obj.optString("direct_mesa_url").takeIf { it.isNotBlank() },
                        directMesaSha256 = obj.optString("direct_mesa_sha256").takeIf { it.isNotBlank() },
                        directPanvkUrl = obj.optString("direct_panvk_url").takeIf { it.isNotBlank() },
                        directPanvkSha256 = obj.optString("direct_panvk_sha256").takeIf { it.isNotBlank() },
                        pkgManager = obj.optString("pkg_manager", "apt").ifBlank { "apt" },
                        libc = obj.optString("libc", "glibc").ifBlank { "glibc" },
                        // R14 (audit M-39/KD-6): a present-but-BLANK stability_tier used to
                        // resolve to "guaranteed" — the OPPOSITE of the missing-key default —
                        // so a sloppy remote registry could surface experimental distros under
                        // the "Guaranteed" filter. Blank now falls back to the tier-derived
                        // default like a missing key does.
                        stabilityTier = obj.optString("stability_tier", "").ifBlank {
                            if (DistroTier.fromWire(obj.optString("tier")) == DistroTier.CORE) "guaranteed" else "experimental"
                        },
                        initSystem = obj.optString("init_system", "systemd").ifBlank { "systemd" },
                        distroFamily = obj.optString("distro_family", "debian").ifBlank { "debian" },
                        supportsFatGui = obj.optBoolean("supports_fat_gui", true),
                        fatGuiClass = obj.optString("fat_gui_class", "A").ifBlank { "A" },
                        fatDeLabel = obj.optString("fat_de_label", ""),
                        waylandReady = obj.optBoolean("wayland_ready", true),
                        estThinRamMb = obj.optInt("est_thin_ram_mb", 220),
                        estFatRamMb = obj.optInt("est_fat_ram_mb", 460),
                        estFatDiskGb = obj.optDouble("est_fat_disk_gb", 5.0).toFloat(),
                        capabilityTier = CapabilityTier.fromWire(obj.optString("capability_tier")),
                        gpuVaultSupported = obj.optBoolean("gpu_vault_supported", true),
                        gpuVaultNote = obj.optString("gpu_vault_note"),
                        suiteCapabilities = obj.optJSONArray("suite_capabilities")?.let { arr ->
                            buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                        } ?: emptyList()
                    )
                }
            }

            return RegistryPayload(
                schemaVersion = schemaVersion,
                lxcBaseUrl = lxcBaseUrl,
                mesaPinnedTag = mesaPinnedTag,
                distros = list,
                sourceLabel = sourceLabel
            )
        }

        fun resolveIconRes(distroId: String): Int = when (distroId) {
            "devuan_excalibur" -> R.drawable.ic_distro_devuan
            "debian_trixie" -> R.drawable.ic_distro_debian
            "ubuntu_lts", "elementary_pantheon", "pop_cosmic" -> R.drawable.ic_distro_ubuntu_lts
            "debian_testing", "parrot_arm64" -> R.drawable.ic_distro_debian_testing
            "kali_arm64" -> R.drawable.ic_distro_kali
            "ubuntu_rolling" -> R.drawable.ic_distro_ubuntu_rolling
            "void_glibc", "gentoo_openrc" -> R.drawable.ic_distro_devuan
            "alpine_arm64", "chimera_arm64" -> R.drawable.ic_distro_debian_testing
            "arch_arm64" -> R.drawable.ic_distro_kali
            "fedora_arm64", "rocky_arm64" -> R.drawable.ic_distro_debian
            "opensuse_tumbleweed", "opensuse_leap" -> R.drawable.ic_distro_ubuntu_rolling
            else -> R.drawable.ic_distro_debian
        }
    }
}
