package com.entropic.linux.runtime

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.entropic.linux.data.PrefsStore

data class PhantomProcessStatus(
    val systemSettingDisabled: Boolean?,
    val manuallyAcknowledged: Boolean,
    val isUnlocked: Boolean,
    val maxSafeChildren: Int
)

/**
 * Unified single-source reader for Android's Phantom Process Monitor (32 child process cap).
 * Reads Settings.Global["settings_enable_monitor_phantom_procs"] with graceful fallback if
 * OEM/Android restricts Settings.Global reads, merges with user acknowledgement, and auto-latches
 * acknowledgement the moment the OS reports restrictions are disabled.
 */
object PhantomProcessGate {

    const val SETTING_KEY = "settings_enable_monitor_phantom_procs"
    const val MAX_PHANTOM_SAFE_CHILDREN = 24
    const val MAX_UNRESTRICTED_CHILDREN = 96

    /**
     * Returns true if Android explicitly reports phantom monitoring is OFF ("false" or "0"),
     * false if explicitly ON ("true" or "1"), or null if unset/unreadable on this ROM.
     */
    fun isMonitorDisabledInSystem(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return runCatching {
            val raw = Settings.Global.getString(context.contentResolver, SETTING_KEY)
                ?.trim()
                ?: return@runCatching null
            when {
                raw.equals("false", ignoreCase = true) || raw == "0" -> true
                raw.equals("true", ignoreCase = true) || raw == "1" -> false
                else -> null
            }
        }.getOrNull()
    }

    fun evaluate(context: Context, prefs: PrefsStore? = null): PhantomProcessStatus {
        val sysDisabled = isMonitorDisabledInSystem(context)
        val store = prefs ?: runCatching { PrefsStore(context) }.getOrNull()
        var manualAck = store?.getGlobalSettings()?.childProcessGuardAck ?: false

        // Auto-sync manual ack once Android confirms the flag is off so UI never nags again
        if (sysDisabled == true && !manualAck && store != null) {
            runCatching {
                store.updateGlobalSettings { it.copy(childProcessGuardAck = true) }
            }
            manualAck = true
        }

        val unlocked = (sysDisabled == true) || manualAck
        return PhantomProcessStatus(
            systemSettingDisabled = sysDisabled,
            manuallyAcknowledged = manualAck,
            isUnlocked = unlocked,
            maxSafeChildren = if (unlocked) MAX_UNRESTRICTED_CHILDREN else MAX_PHANTOM_SAFE_CHILDREN
        )
    }

    fun isUnlocked(context: Context, prefs: PrefsStore? = null): Boolean =
        evaluate(context, prefs).isUnlocked
}
