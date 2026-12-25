package com.entropic.linux.runtime

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.view.MotionEvent
import android.view.View
import com.entropic.linux.EntropicContracts

/**
 * Standalone-safe coexistence bridge with EntropicUI (`com.entropic.ui`).
 *
 * Design invariant:
 * - When `com.entropic.ui` is not installed, `isInstalled()` returns false in O(1) and zero
 *   companion UI controls are displayed inside EntropicLinux.
 * - When installed together, EntropicLinux pushes live `ContentObserver` notifications on every
 *   Hydrant state / alias / icon / install change and exposes 1-click return to the EntropicUI
 *   desktop shell while keeping Linux Hydrants alive in the background.
 */
object EntropicUiCompanion {

    const val PACKAGE_NAME = "com.entropic.ui"
    val PROVIDER_DISTROS_URI: Uri = Uri.parse("content://${EntropicContracts.PROVIDER_AUTHORITY}/distros")

    fun isInstalled(context: Context): Boolean = getVersionName(context) != null

    fun getVersionName(context: Context): String? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(PACKAGE_NAME, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(PACKAGE_NAME, 0)
        }
        info.versionName ?: "installed"
    }.getOrNull()

    /**
     * Pushes a real-time delta notification to EntropicUI's ContentObserver on
     * `content://com.entropic.linux.provider/distros`. Safe no-op if no observers are registered.
     */
    fun notifyProviderChanged(context: Context) {
        runCatching {
            context.applicationContext.contentResolver.notifyChange(PROVIDER_DISTROS_URI, null)
        }
    }

    /**
     * Returns cleanly to the EntropicUI desktop launcher without terminating active Linux Hydrants.
     */
    fun openEntropicUiDesktop(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Shared desktop pointer hover helper for workstation cards, buttons, and top-bar pills.
     */
    fun attachDesktopHover(view: View, idleBg: Drawable, hoverBg: Drawable) {
        view.background = idleBg
        view.setOnHoverListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> v.background = hoverBg
                MotionEvent.ACTION_HOVER_EXIT -> v.background = idleBg
            }
            false
        }
    }
}
