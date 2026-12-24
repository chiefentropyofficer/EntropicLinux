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

    fun loadRegistry(): RegistryPayload {
        val remoteOverride = File(EntropicContracts.configDir(context), EntropicContracts.FILE_REMOTE_REGISTRY)
        if (remoteOverride.isFile && remoteOverride.length() > 32L) {
            runCatching {
                val parsed = parseRegistryJson(remoteOverride.readText(), "remote-override")
                if (parsed.distros.isNotEmpty()) return parsed
            }
        }
        val bundledJson = context.assets.open("registry-fallback.json")
            .bufferedReader()
            .use { it.readText() }
        return parseRegistryJson(bundledJson, "bundled-fallback")
    }

    fun allDistros(): List<DistroDefinition> = loadRegistry().distros

    fun visibleDistros(includeExpandable: Boolean): List<DistroDefinition> {
        val all = allDistros()
        return if (includeExpandable) all else all.filter { it.tier == DistroTier.CORE }
    }

    fun findById(distroId: String): DistroDefinition? =
        allDistros().firstOrNull { it.id == distroId }

    companion object {
        fun parseRegistryJson(rawJson: String, sourceLabel: String): RegistryPayload {
            val root = JSONObject(rawJson)
            val schemaVersion = root.optInt("schema_version", 1)
            val lxcBaseUrl = root.optString("lxc_base_url", "https://images.linuxcontainers.org")
                .trimEnd('/')
            val mesaPinnedTag = root.optString("mesa_pinned_tag", "latest")
            val array = root.optJSONArray("distros")
            val list = mutableListOf<DistroDefinition>()

            if (array != null) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isEmpty()) continue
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
                        pkgManager = obj.optString("pkg_manager", "apt").ifBlank { "apt" },
                        libc = obj.optString("libc", "glibc").ifBlank { "glibc" },
                        stabilityTier = obj.optString("stability_tier", if (DistroTier.fromWire(obj.optString("tier")) == DistroTier.CORE) "guaranteed" else "experimental").ifBlank { "guaranteed" }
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
            "ubuntu_lts" -> R.drawable.ic_distro_ubuntu_lts
            "debian_testing" -> R.drawable.ic_distro_debian_testing
            "kali_arm64" -> R.drawable.ic_distro_kali
            "ubuntu_rolling" -> R.drawable.ic_distro_ubuntu_rolling
            "void_glibc", "void_musl" -> R.drawable.ic_distro_devuan
            "alpine_arm64" -> R.drawable.ic_distro_debian_testing
            "arch_arm64" -> R.drawable.ic_distro_kali
            "fedora_arm64", "rocky_arm64", "alma_arm64" -> R.drawable.ic_distro_debian
            "opensuse_tumbleweed" -> R.drawable.ic_distro_ubuntu_rolling
            else -> R.drawable.ic_distro_debian
        }
    }
}
