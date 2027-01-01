package com.entropic.linux.deploy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.entropic.linux.EntropicContracts
import com.entropic.linux.R
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.ui.trampoline.DistroLaunchTrampolineActivity
import java.io.File

enum class AliasSyncOutcome {
    APPLIED,
    NO_CHANGES,
    DEFERRED_SESSION_ACTIVE
}

class AliasManager(
    private val context: Context,
    private val catalog: DistroCatalog,
    private val prefs: PrefsStore
) {
    fun syncAllAliases(): AliasSyncOutcome {
        if (EntropicContracts.isSessionLive(context)) {
            prefs.updateGlobalSettings { it.copy(pendingAliasSync = true) }
            return AliasSyncOutcome.DEFERRED_SESSION_ACTIVE
        }

        val pm = context.packageManager
        var changedCount = 0

        for (distro in catalog.allDistros()) {
            if (distro.aliasClass.isBlank()) continue
            val cfg = prefs.getDistroConfig(distro.id, distro.defaultDe)
            val fsReady = EntropicContracts.isDistroFilesystemReady(context, distro.id)
            val shouldEnable = cfg.isDeployed && fsReady && cfg.aliasEnabled

            val component = ComponentName(context.packageName, distro.aliasClass)
            // E3: alias_class is free-form remote-registry data — a class not declared in
            // this package's manifest makes get/setComponentEnabledSetting throw
            // IllegalArgumentException (crashing every Landing/Console onResume). Guard per
            // component so one bad catalog entry can never crash-loop the UI; invalid or
            // foreign-reused classes are simply skipped.
            val toggled = runCatching {
                val currentState = pm.getComponentEnabledSetting(component)
                val targetState = if (shouldEnable) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                if (currentState != targetState) {
                    pm.setComponentEnabledSetting(
                        component,
                        targetState,
                        PackageManager.DONT_KILL_APP
                    )
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (toggled) changedCount++
        }

        // F16: only touch the state file when the pending flag was actually set — the old
        // unconditional write made every first-run sync a no-op read-modify-write of the
        // whole state JSON (plus its .bak copy).
        if (prefs.getGlobalSettings().pendingAliasSync) {
            prefs.updateGlobalSettings { it.copy(pendingAliasSync = false) }
        }
        if (changedCount > 0) {
            EntropicUiCompanion.notifyProviderChanged(context)
        }
        return if (changedCount > 0) AliasSyncOutcome.APPLIED else AliasSyncOutcome.NO_CHANGES
    }

    fun setAliasDesiredState(distroId: String, enabled: Boolean): AliasSyncOutcome {
        val distro = catalog.findById(distroId) ?: return AliasSyncOutcome.NO_CHANGES
        prefs.updateDistroConfig(distro.id, distro.defaultDe) {
            it.copy(aliasEnabled = enabled)
        }
        val outcome = syncAllAliases()
        // Always notify companion launchers (EntropicUI) immediately even if manifest alias toggle was deferred
        EntropicUiCompanion.notifyProviderChanged(context)
        return outcome
    }

    companion object {
        fun customIconFile(context: Context, distroId: String): File =
            File(File(EntropicContracts.configDir(context), "icons").apply { mkdirs() }, "$distroId.png")
    }
}
