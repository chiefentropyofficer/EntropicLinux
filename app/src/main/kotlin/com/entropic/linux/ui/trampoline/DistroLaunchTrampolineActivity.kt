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

open class DistroLaunchTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = PrefsStore(this)
        val catalog = DistroCatalog(this)
        val gate = PermissionGate(this, prefs)

        val isInternalCaller = isInternalAppCaller()
        val isTrustedCaller = isInternalCaller || isTrustedCompanionCaller()
        val distroId = resolveTargetDistroId(catalog, isInternalCaller, isTrustedCaller)

        if (distroId.isNullOrBlank()) {
            routeToConsole(null, openRecovery = false)
            return
        }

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
        // R8-1: when this distro already has a LIVE node, stamp ITS actual mode instead of
        // the cfg-derived one — this lane is the home-screen-icon return path, and the
        // service only hot-attaches on a mode match; a cfg override on a live node running
        // in another mode (e.g. a Safe-2D DESKTOP node on a browser-mode distro) tears the
        // node down and cold-boots it into the cfg mode, losing unsaved guest work merely
        // for returning to the app. Same fix as R7-7's other lanes; no live node -> the
        // cfg mode stands. (One-shot click path — a single small state-file read is fine
        // here; the resume-frequency site is handled by R8-7's snapshot.)
        val targetMode = EntropicContracts.liveNodeLaunchModeWire(this, distroId)
            ?.let { LaunchMode.fromWire(it) } ?: cfg.launchMode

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
            val fromUid = runCatching { launchedFromUid }.getOrDefault(-1)
            val fromPkg = runCatching { launchedFromPackage }.getOrNull()
            if (fromUid == android.os.Process.myUid() && fromPkg == packageName) return true
        }
        return false
    }

    private fun isTrustedCompanionCaller(): Boolean {
        // DistroControlTrampolineActivity is gated by AMS with protectionLevel="signature"
        // permission com.entropic.linux.permission.CONTROL_SESSION across API 30-36.
        if (this is DistroControlTrampolineActivity) return true

        val uiPkg = EntropicUiCompanion.PACKAGE_NAME
        if (callingPackage == uiPkg && hasMatchingSignature(uiPkg)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fromPkg = runCatching { launchedFromPackage }.getOrNull()
            val fromUid = runCatching { launchedFromUid }.getOrDefault(-1)
            if (fromPkg == uiPkg && fromUid > 0 && uidBelongsToPackage(fromUid, uiPkg) && hasMatchingSignature(uiPkg)) {
                return true
            }
        }
        return false
    }

    private fun hasMatchingSignature(otherPackage: String): Boolean = runCatching {
        @Suppress("DEPRECATION")
        packageManager.checkSignatures(packageName, otherPackage) == PackageManager.SIGNATURE_MATCH
    }.getOrDefault(false)

    /** R6-9: bare intent extras cannot be forged by a foreign app — the pinned launch token. */
    private fun carriesLaunchToken(): Boolean =
        intent.getStringExtra(EntropicContracts.EXTRA_LAUNCH_TOKEN) == EntropicContracts.pinnedLaunchToken(this)

    private fun isLauncherReferrer(): Boolean {
        // Best-effort launcher caller check for the exported entry points that cannot be
        // token-gated (drawer aliases / metaData resolution). The referrer is set by the system
        // for genuine icon taps and names the launching app.
        //
        // Two hardenings over the old HOME-category-resolver match (any app could pass it by
        // merely DECLARING a HOME-category activity):
        //  1. Crafted referrers are rejected outright: Activity.getReferrer() honors the
        //     EXTRA_REFERRER_NAME intent extra, which the system never sets for a Home icon
        //     tap — only a foreign app spoofing a launcher's referrer sets it.
        //  2. A surviving referrer package must actually HOLD the system Home role
        //     (the user's default launcher), not just resolve a HOME intent.
        // R6-9: a null referrer (or a referrer Uri with no host) no longer passes by default.
        // Genuine launcher icon taps get a system-filled referrer; null referrers come from
        // non-activity contexts (a foreign Service/Receiver blind-starting the exported
        // alias), so they must carry this install's private launch token or they fall
        // through to benign Console routing instead of blind-starting a desktop session.
        //
        // R14 (audit F-5): the referrer is an UNTRUSTED HINT. AOSP's getReferrer()
        // (Activity.java) honors TWO craftable intent extras first — the String
        // EXTRA_REFERRER_NAME *and* the Uri EXTRA_REFERRER ("returned as-is"; the docs
        // say outright: "this is not a security feature — applications can spoof it").
        // The old check only inspected the String extra, and it returned true for
        // pkg == packageName BEFORE the crafted-extra checks, so both of these
        // blind-started a desktop session with no user interaction:
        //   a) EXTRA_REFERRER = android-app://<default-launcher>   (Uri extra, unchecked)
        //   b) EXTRA_REFERRER_NAME = "android-app://com.entropic.linux" (self short-circuit)
        // Hardened rules:
        //   1. An intent that CARRIES either referrer extra is rejected outright — the
        //      system fills getReferrer() out-of-band for genuine taps and never puts
        //      these extras into the intent, so their mere presence means spoofing.
        //   2. The self-package fast path never short-circuits: a referrer claiming
        //      this package must survive the same crafted-extra and caller checks.
        //   3. API 34+: corroborate the (now-clean) referrer hint with the
        //      system-filled, non-spoofable launchedFromPackage; a mismatch rejects.
        //   4. API <34: with both extra vectors rejected the surviving referrer is
        //      system-filled, so the self-package and Home-role checks stay trustworthy.
        val ref = referrer ?: return carriesLaunchToken()
        // Activity.getReferrer() already returns a Uri whose host is the calling package.
        val pkg = ref.host ?: return carriesLaunchToken()
        val craftedReferrerName = intent.getStringExtra(Intent.EXTRA_REFERRER_NAME)
        if (!craftedReferrerName.isNullOrBlank()) return false
        // The untyped getParcelableExtra(String) runs on every API level 30-36 (the
        // Class-typed overload only exists from API 33).
        @Suppress("DEPRECATION")
        val craftedReferrerUri = intent.getParcelableExtra(Intent.EXTRA_REFERRER) as? android.net.Uri
        if (craftedReferrerUri != null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fromPkg = runCatching { launchedFromPackage }.getOrNull()
            if (fromPkg != null && fromPkg != pkg) return false
        }
        val caller = callingPackage
        if (caller != null && caller != pkg) return false
        if (pkg == packageName) return true
        return isHomeRoleHolder(pkg)
    }

    /**
     * True when [pkg] may legitimately have tapped a Home icon.
     *
     * Layered, public-SDK-only:
     *  1. `resolveActivity(ACTION_MAIN/HOME, MATCH_DEFAULT_ONLY)` gives the set default
     *     launcher — a strict match. (RoleManager.getRoleHolders() is a @SystemApi gated by
     *     MANAGE_ROLE_HOLDERS — an ordinary app's call throws SecurityException and the
     *     constant is not on the public android.jar at all, which fail-opened the gate.)
     *  2. When NO default is resolvable — null, or the framework ResolverActivity
     *     (package "android": multiple launchers installed, user has not chosen one; AOSP
     *     resolveIntent returns the resolver rather than null in that state) — fall back to
     *     the legacy best-effort check (referrer merely declares a HOME activity). This
     *     keeps genuine drawer-alias taps working on multi-launcher devices; the spoofable
     *     fallback applies ONLY in the no-default state, where any installed app could
     *     equally become the launcher by user choice anyway.
     *  3. A different real default being set → strict reject.
     */
    private fun isHomeRoleHolder(pkg: String): Boolean = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.resolveActivity(home, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val defaultHome = resolved?.activityInfo?.packageName
        when (defaultHome) {
            pkg -> true
            null, "android" -> pkgDeclaresHomeActivity(pkg)
            else -> false
        }
    }.getOrDefault(false) // R6-9: an exception in the role probe must fail CLOSED, not open

    /** Legacy best-effort: the referrer package resolves a HOME-category activity. */
    private fun pkgDeclaresHomeActivity(pkg: String): Boolean = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolvers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(home, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(home, 0)
        }
        resolvers.any { it.activityInfo?.packageName == pkg }
    }.getOrDefault(false) // R6-9: fail closed — a resolver crash must not open the alias lane

    private fun uidBelongsToPackage(uid: Int, expectedPackage: String): Boolean = runCatching {
        packageManager.getPackagesForUid(uid)?.contains(expectedPackage) == true
    }.getOrDefault(false)

    private fun resolveTargetDistroId(
        catalog: DistroCatalog,
        isInternalCaller: Boolean,
        isTrustedCaller: Boolean
    ): String? {
        val extraId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)?.takeIf { it.isNotBlank() }
        if (isInternalCaller && extraId != null) {
            return extraId
        }
        if (isTrustedCaller && extraId != null && catalog.findById(extraId) != null) {
            return extraId
        }
        // Accept pinned Home launcher shortcuts (ShortcutManagerCompat) only when the launch
        // intent carries this install's private pin token. Shortcuts are minted by our own
        // DistroIconCustomizer with the token embedded, while a foreign app firing
        // ACTION_VIEW + EXTRA_DISTRO_ID at the exported activity cannot guess it — such deep
        // links fall through to benign Console routing instead of blind-starting a heavy
        // distro session (no permission, no user interaction required previously).
        if (extraId != null && intent.action == Intent.ACTION_VIEW &&
            catalog.findById(extraId) != null &&
            intent.getStringExtra(EntropicContracts.EXTRA_LAUNCH_TOKEN) == EntropicContracts.pinnedLaunchToken(this)
        ) {
            return extraId
        }

        // Drawer-alias and metaData resolution cannot carry a token (the launcher synthesizes a
        // bare explicit intent for a tapped icon), so fall back to a best-effort caller check:
        // the system-set referrer of a genuine Home-screen icon tap is the launcher itself.
        // Other referrers only get Console routing; a missing referrer (R6-9: typical of a
        // foreign background component) must carry the launch token or is likewise refused.
        if (!isInternalCaller && !isTrustedCaller && !isLauncherReferrer()) return null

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
