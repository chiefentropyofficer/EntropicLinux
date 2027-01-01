package com.entropic.linux.deploy

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.runtime.DeviceCaps
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.OemProfile
import com.entropic.linux.runtime.PhantomProcessGate

enum class PermissionGateId {
    ALL_FILES_STORAGE,
    NOTIFICATIONS,
    BATTERY_UNRESTRICTED,
    MAGICOS_APP_LAUNCH,
    PHANTOM_PROCESS_GUARD,
    OVERLAY_OPTIONAL
}

data class PermissionCheckItem(
    val id: PermissionGateId,
    val title: String,
    val rationale: String,
    val granted: Boolean,
    val required: Boolean,
    val actionLabel: String,
    val supportsManualAck: Boolean = false
)

data class ReadinessReport(
    val items: List<PermissionCheckItem>
) {
    val allRequiredGranted: Boolean
        get() = items.filter { it.required }.all { it.granted }

    val missingRequiredCount: Int
        get() = items.count { it.required && !it.granted }
}

class PermissionGate(
    private val context: Context,
    private val prefs: PrefsStore
) {
    private val hardwareProbe = HardwareProbe(context)

    private data class OemBatteryCard(
        val title: String,
        val rationale: String,
        val buttonLabel: String
    )

    private fun cardForOem(profile: OemProfile): OemBatteryCard = when (profile) {
        OemProfile.SAMSUNG -> OemBatteryCard(
            title = "Samsung One UI Unrestricted Battery",
            rationale = "Open App Info -> Battery and select Unrestricted so One UI does not put :session into deep sleep during installs or renders.",
            buttonLabel = "App Battery"
        )
        OemProfile.HONOR_HUAWEI -> OemBatteryCard(
            title = "Honor / Huawei Manual App Launch",
            rationale = "Set EntropicLinux to Manage Manually (Auto-launch, Secondary launch, Run in background) so :session stays on performance cores.",
            buttonLabel = "App Launch"
        )
        OemProfile.XIAOMI_POCO -> OemBatteryCard(
            title = "Xiaomi / Poco HyperOS Background Execution",
            rationale = "Set Battery Saver to No Restrictions and allow background autostart so MIUI/HyperOS does not freeze the container.",
            buttonLabel = "App Battery"
        )
        OemProfile.GENERIC -> OemBatteryCard(
            title = "OEM Background Execution Allowance",
            rationale = "Ensure your vendor battery manager allows unrestricted background execution for EntropicLinux.",
            buttonLabel = "App Info"
        )
    }

    /** [caps] lets callers that already hold a fresh probe (e.g. the console's TTL cache) skip re-probing. */
    fun evaluate(caps: DeviceCaps? = null): ReadinessReport {
        val global = prefs.getGlobalSettings()
        val oem = cardForOem((caps ?: hardwareProbe.probe()).oemProfile)
        val storageOk = Environment.isExternalStorageManager()
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        val overlayOk = Settings.canDrawOverlays(context)
        val phantomStatus = PhantomProcessGate.evaluate(context, prefs)
        val phantomOk = phantomStatus.isUnlocked
        val phantomRationale = when {
            phantomStatus.systemSettingDisabled == true ->
                "Verified OFF in Android Developer Options (${phantomStatus.maxSafeChildren} concurrent child processes unlocked)."
            phantomStatus.manuallyAcknowledged ->
                "Marked enabled (${phantomStatus.maxSafeChildren} concurrent child processes unlocked)."
            else ->
                "Recommended: enable 'Disable child process restrictions' in Developer Options to raise Android's 32-process cap to 96. Never blocks Settings, Shell, or launches."
        }

        val items = listOf(
            PermissionCheckItem(
                id = PermissionGateId.ALL_FILES_STORAGE,
                title = "All Files Access (/sdcard Native Bind)",
                rationale = "Mounts Android DCIM, Movies, and Downloads straight into Linux with zero file copying.",
                granted = storageOk,
                required = true,
                actionLabel = if (storageOk) "Open Settings" else "Grant Storage"
            ),
            PermissionCheckItem(
                id = PermissionGateId.NOTIFICATIONS,
                title = "Persistent Session Notification",
                rationale = "Required on Android 13-17 so the :session foreground service stays alive during long renders.",
                granted = notifOk,
                required = true,
                actionLabel = if (notifOk) "Open Settings" else "Allow Alerts"
            ),
            PermissionCheckItem(
                id = PermissionGateId.BATTERY_UNRESTRICTED,
                title = "Ignore Android Battery Optimizations",
                rationale = "Prevents Doze from throttling CPU cores or suspending background apt installs and exports.",
                granted = batteryOk,
                required = true,
                actionLabel = if (batteryOk) "Open Settings" else "Unrestrict"
            ),
            PermissionCheckItem(
                id = PermissionGateId.MAGICOS_APP_LAUNCH,
                title = oem.title,
                rationale = oem.rationale,
                granted = global.magicOsBatteryAck,
                required = false,
                actionLabel = oem.buttonLabel,
                supportsManualAck = true
            ),
            PermissionCheckItem(
                id = PermissionGateId.PHANTOM_PROCESS_GUARD,
                title = "Disable Child Process Restrictions",
                rationale = phantomRationale,
                granted = phantomOk,
                required = false,
                actionLabel = "Dev Options",
                supportsManualAck = (phantomStatus.systemSettingDisabled != true)
            ),
            PermissionCheckItem(
                id = PermissionGateId.OVERLAY_OPTIONAL,
                title = "Display Over Other Apps (Optional)",
                rationale = "Allows seamless direct foreground handoff when triggered from launcher icons.",
                granted = overlayOk,
                required = false,
                actionLabel = if (overlayOk) "Open Settings" else "Enable Overlay"
            )
        )
        return ReadinessReport(items)
    }

    fun buildSettingsIntent(id: PermissionGateId): Intent {
        val pkgUri = Uri.parse("package:${context.packageName}")
        return when (id) {
            PermissionGateId.ALL_FILES_STORAGE -> {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri).takeIf {
                    it.resolveActivity(context.packageManager) != null
                } ?: Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            }
            PermissionGateId.NOTIFICATIONS -> {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            }
            PermissionGateId.BATTERY_UNRESTRICTED -> {
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
            }
            PermissionGateId.MAGICOS_APP_LAUNCH -> {
                buildOemBatteryIntent(pkgUri)
            }
            PermissionGateId.PHANTOM_PROCESS_GUARD -> {
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).takeIf {
                    it.resolveActivity(context.packageManager) != null
                } ?: Intent(Settings.ACTION_SETTINGS)
            }
            PermissionGateId.OVERLAY_OPTIONAL -> {
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            }
        }
    }

    private fun buildOemBatteryIntent(pkgUri: Uri): Intent {
        val profile = hardwareProbe.probe().oemProfile
        if (profile == OemProfile.HONOR_HUAWEI) {
            val honorCandidates = listOf(
                ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.power.ui.HwPowerManagerActivity")
            )
            for (cn in honorCandidates) {
                val candidate = Intent().setComponent(cn)
                if (candidate.resolveActivity(context.packageManager) != null) {
                    return candidate
                }
            }
        }
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
    }
}
