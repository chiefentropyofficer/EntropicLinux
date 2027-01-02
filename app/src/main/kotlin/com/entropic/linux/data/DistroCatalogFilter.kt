package com.entropic.linux.data

enum class InstallFilter(val label: String) {
    ALL("All"),
    INSTALLED("Installed"),
    RUNNING("Running")
}

enum class InitFilter(val label: String) {
    ALL("All Init"),
    NO_SYSTEMD("No-systemd"),
    SYSTEMD("systemd"),
    OPENRC("OpenRC"),
    RUNIT("runit"),
    SYSV("SysV"),
    DINIT("dinit")
}

enum class GuiFilter(val label: String) {
    ALL("All GUI"),
    FAT_READY("Fat + Thin"),
    THIN_ONLY("Thin Only")
}

enum class FamilyFilter(val label: String) {
    ALL("All Bases"),
    DEBIAN_APT("Debian/Ubuntu"),
    ARCH_PACMAN("Arch"),
    ALPINE_CHIMERA_APK("Alpine/Chimera"),
    VOID_XBPS("Void"),
    RPM_DNF("Fedora/RHEL"),
    SUSE_ZYPPER("openSUSE"),
    GENTOO_NIX("Gentoo")
}

enum class StabilityFilter(val label: String) {
    ALL("All Tiers"),
    GUARANTEED("Guaranteed"),
    EXPERIMENTAL("Experimental")
}

enum class CatalogSortMode(val label: String) {
    RECOMMENDED("Best for Device"),
    LIGHTEST_RAM("Lightest RAM"),
    BEAUTIFIED_FIRST("Beautified (Fat) First"),
    NO_SYSTEMD_FIRST("No-systemd First"),
    ALPHABETICAL("A–Z")
}

data class DistroCatalogFilterState(
    val installFilter: InstallFilter = InstallFilter.ALL,
    val initFilter: InitFilter = InitFilter.ALL,
    val guiFilter: GuiFilter = GuiFilter.ALL,
    val familyFilter: FamilyFilter = FamilyFilter.ALL,
    val stabilityFilter: StabilityFilter = StabilityFilter.ALL,
    val waylandOnly: Boolean = false,
    val sortMode: CatalogSortMode = CatalogSortMode.RECOMMENDED
) {
    val isDefault: Boolean
        get() = installFilter == InstallFilter.ALL &&
            initFilter == InitFilter.ALL &&
            guiFilter == GuiFilter.ALL &&
            familyFilter == FamilyFilter.ALL &&
            stabilityFilter == StabilityFilter.ALL &&
            !waylandOnly &&
            sortMode == CatalogSortMode.RECOMMENDED

    fun apply(
        distros: List<DistroDefinition>,
        fatHardwareReady: Boolean,
        installedIds: Set<String> = emptySet(),
        runningIds: Set<String> = emptySet()
    ): List<DistroDefinition> {
        val filtered = distros.filter { d ->
            val instOk = when (installFilter) {
                InstallFilter.ALL -> true
                InstallFilter.INSTALLED -> d.id in installedIds
                InstallFilter.RUNNING -> d.id in runningIds
            }
            val initOk = when (initFilter) {
                InitFilter.ALL -> true
                InitFilter.NO_SYSTEMD -> d.isSystemdFree
                InitFilter.SYSTEMD -> d.initSystem.equals("systemd", ignoreCase = true)
                InitFilter.OPENRC -> d.initSystem.equals("openrc", ignoreCase = true)
                InitFilter.RUNIT -> d.initSystem.equals("runit", ignoreCase = true)
                InitFilter.SYSV -> d.initSystem.equals("sysvinit", ignoreCase = true)
                InitFilter.DINIT -> d.initSystem.equals("dinit", ignoreCase = true)
            }
            val guiOk = when (guiFilter) {
                GuiFilter.ALL -> true
                GuiFilter.FAT_READY -> d.supportsFatGui
                // R14 (audit M-36/KD-2): all 18 shipped distros declare supports_fat_gui,
                // so the old !supportsFatGui predicate was permanently empty — the chip
                // never produced a result. "Thin Only" means lightweight/minimal-RAM
                // systems: filter on the lightweight/specialized capability tiers.
                GuiFilter.THIN_ONLY -> d.capabilityTier in setOf(CapabilityTier.LIGHTWEIGHT, CapabilityTier.SPECIALIZED)
            }
            val famOk = when (familyFilter) {
                FamilyFilter.ALL -> true
                FamilyFilter.DEBIAN_APT -> d.pkgManager.equals("apt", ignoreCase = true)
                FamilyFilter.ARCH_PACMAN -> d.pkgManager.equals("pacman", ignoreCase = true)
                FamilyFilter.ALPINE_CHIMERA_APK -> d.pkgManager.equals("apk", ignoreCase = true)
                FamilyFilter.VOID_XBPS -> d.pkgManager.equals("xbps", ignoreCase = true)
                FamilyFilter.RPM_DNF -> d.pkgManager.equals("dnf", ignoreCase = true)
                FamilyFilter.SUSE_ZYPPER -> d.pkgManager.equals("zypper", ignoreCase = true)
                FamilyFilter.GENTOO_NIX -> d.pkgManager.equals("portage", ignoreCase = true) || d.pkgManager.equals("nix", ignoreCase = true)
            }
            val stabOk = when (stabilityFilter) {
                StabilityFilter.ALL -> true
                StabilityFilter.GUARANTEED -> d.stabilityTier.equals("guaranteed", ignoreCase = true)
                StabilityFilter.EXPERIMENTAL -> !d.stabilityTier.equals("guaranteed", ignoreCase = true)
            }
            val wlOk = !waylandOnly || d.waylandReady
            instOk && initOk && guiOk && famOk && stabOk && wlOk
        }

        return when (sortMode) {
            CatalogSortMode.RECOMMENDED -> filtered.sortedWith(
                compareByDescending<DistroDefinition> { it.stabilityTier.equals("guaranteed", ignoreCase = true) }
                    .thenBy { it.capabilityTier.rank }
                    .thenByDescending { if (fatHardwareReady) it.supportsFatGui else it.estThinRamMb <= 200 }
                    .thenBy { it.estThinRamMb }
            )
            CatalogSortMode.LIGHTEST_RAM -> filtered.sortedBy { it.estThinRamMb }
            CatalogSortMode.BEAUTIFIED_FIRST -> filtered.sortedWith(
                compareByDescending<DistroDefinition> { it.supportsFatGui }
                    .thenByDescending { it.fatGuiClass.equals("B", ignoreCase = true) }
                    .thenByDescending { it.stabilityTier.equals("guaranteed", ignoreCase = true) }
                    .thenBy { it.displayName }
            )
            CatalogSortMode.NO_SYSTEMD_FIRST -> filtered.sortedWith(
                compareByDescending<DistroDefinition> { it.isSystemdFree }
                    .thenByDescending { it.stabilityTier.equals("guaranteed", ignoreCase = true) }
                    .thenBy { it.estThinRamMb }
            )
            CatalogSortMode.ALPHABETICAL -> filtered.sortedBy { it.displayName.lowercase() }
        }
    }
}
