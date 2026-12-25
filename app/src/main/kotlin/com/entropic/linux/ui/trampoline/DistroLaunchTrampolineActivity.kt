package com.entropic.linux.ui.trampoline

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.deploy.PermissionGate
import com.entropic.linux.runtime.EntropicDisplayBridge
import com.entropic.linux.runtime.EntropicSessionService
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.ui.console.ConsoleActivity
import com.entropic.linux.ui.desktop.DesktopActivity
import java.io.File

class DistroLaunchTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = PrefsStore(this)
        val catalog = DistroCatalog(this)
        val gate = PermissionGate(this, prefs)
        val distroId = resolveTargetDistroId(catalog)

        if (distroId.isNullOrBlank()) {
            routeToConsole(null, openRecovery = false)
            return
        }

        val isInternalCaller = isInternalAppCaller()
        val isTrustedCaller = isInternalCaller || isTrustedCompanionCaller()
        val uiAction = if (isTrustedCaller) {
            intent.getStringExtra(EntropicContracts.EXTRA_UI_ACTION)?.uppercase().orEmpty()
        } else {
            ""
        }

        // Handle direct companion control actions (from EntropicUI or internal callers)
        when (uiAction) {
            EntropicContracts.UI_ACTION_OPEN_CONSOLE -> {
                routeToConsole(distroId, openRecovery = false)
                return
            }
            EntropicContracts.UI_ACTION_SUSPEND -> {
                if (EntropicContracts.isDistroLive(this, distroId)) {
                    runCatching {
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_PAUSE_SESSION
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                        })
                    }
                    EntropicUiCompanion.notifyProviderChanged(this)
                }
                finish()
                return
            }
            EntropicContracts.UI_ACTION_STOP -> {
                if (EntropicContracts.isDistroLive(this, distroId)) {
                    runCatching {
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                        })
                    }
                    EntropicUiCompanion.notifyProviderChanged(this)
                }
                finish()
                return
            }
        }

        val def = catalog.findById(distroId)
        val cfg = def?.let { prefs.getDistroConfig(it.id, it.defaultDe) }
        val fsReady = EntropicContracts.isDistroFilesystemReady(this, distroId)
        val readiness = gate.evaluate()
        val rootfsBase = EntropicContracts.distroBaseDir(this, distroId)
        val displayPreflight = EntropicDisplayBridge.describeDisplayStack(this, rootfsBase)

        if (!readiness.allRequiredGranted || def == null || cfg == null || !cfg.isDeployed || !fsReady || !displayPreflight.ready) {
            routeToConsole(distroId, openRecovery = cfg?.isDeployed == true && !fsReady)
            return
        }

        val fixDe = cfg.deFlavor == DesktopFlavor.LXQT &&
            !File(rootfsBase, "usr/bin/startlxqt").exists() &&
            File(rootfsBase, "usr/bin/startxfce4").exists()
        if (fixDe) {
            prefs.updateDistroConfig(def.id, def.defaultDe) {
                it.copy(deFlavor = DesktopFlavor.XFCE)
            }
        }

        val safeGraphics = if (isTrustedCaller) {
            intent.getBooleanExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, false) ||
                uiAction == EntropicContracts.UI_ACTION_SAFE_2D
        } else {
            false
        }
        val forceProot = if (isInternalCaller) intent.getBooleanExtra(EntropicContracts.EXTRA_FORCE_PROOT, false) else false
        val targetMode = cfg.launchMode

        prefs.updateGlobalSettings { it.copy(activeDistroId = distroId) }

        val serviceIntent = Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_START_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safeGraphics)
            putExtra(EntropicContracts.EXTRA_FORCE_PROOT, forceProot)
            putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, targetMode.wireValue)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        EntropicUiCompanion.notifyProviderChanged(this)

        val desktopIntent = Intent(this, DesktopActivity::class.java).apply {
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safeGraphics)
            putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, targetMode.wireValue)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(desktopIntent)
        finish()
    }

    private fun isInternalAppCaller(): Boolean {
        if (callingPackage == packageName) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (runCatching { launchedFromPackage == packageName }.getOrDefault(false)) return true
        }
        return false
    }

    private fun isTrustedCompanionCaller(): Boolean {
        val uiPkg = EntropicUiCompanion.PACKAGE_NAME
        val callerMatches = (callingPackage == uiPkg) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                runCatching { launchedFromPackage == uiPkg }.getOrDefault(false))
        if (!callerMatches) return false
        return runCatching {
            @Suppress("DEPRECATION")
            packageManager.checkSignatures(packageName, uiPkg) == PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
    }

    private fun resolveTargetDistroId(catalog: DistroCatalog): String? {
        val extraId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)?.takeIf { it.isNotBlank() }
        if ((isInternalAppCaller() || isTrustedCompanionCaller()) && extraId != null && catalog.findById(extraId) != null) {
            return extraId
        }
        // Accept pinned Home launcher shortcuts (ShortcutManagerCompat) ONLY for validated catalog distro IDs
        if (extraId != null && intent.action == Intent.ACTION_VIEW && catalog.findById(extraId) != null) {
            return extraId
        }

        // Primary alias match: immune to OEM getActivityInfo resolving target instead of alias
        val launchedClass = intent.component?.className ?: componentName.className
        catalog.allDistros().firstOrNull { d ->
            d.aliasClass.isNotBlank() && (d.aliasClass == launchedClass || launchedClass.endsWith(d.aliasClass))
        }?.let { return it.id }

        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getActivityInfo(
                    componentName,
                    PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getActivityInfo(componentName, PackageManager.GET_META_DATA)
            }
        }.getOrNull()

        return info?.metaData?.getString(EntropicContracts.META_DISTRO_ID)
    }

    private fun routeToConsole(distroId: String?, openRecovery: Boolean) {
        val consoleIntent = Intent(this, ConsoleActivity::class.java).apply {
            if (!distroId.isNullOrBlank()) {
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            }
            putExtra(EntropicContracts.EXTRA_OPEN_RECOVERY, openRecovery)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(consoleIntent)
        finish()
    }
}
