package com.entropic.linux.ui.console

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.deploy.AliasManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import com.entropic.linux.ui.datum.DatumTokens

object DistroIconCustomizer {

    private const val CDN_BASE = "https://cdn.jsdelivr.net/gh/homarr-labs/dashboard-icons/png/"

    /** F15: icons never need more than 512px on any launcher density — decode with an
     *  inSampleSize capped to that target instead of materializing full-resolution bitmaps
     *  (a stray 4K PNG used to become a 64MB ARGB bitmap for a 56dp preview). */
    private const val MAX_ICON_DIM_PX = 512

    private fun sampleSizeFor(width: Int, height: Int): Int {
        var sample = 1
        while (width / sample > MAX_ICON_DIM_PX || height / sample > MAX_ICON_DIM_PX) {
            sample *= 2
        }
        return sample
    }

    private fun decodeCappedBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight) }
        )
    }

    private fun decodeCappedFile(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight) }
        )
    }

    private val POPULAR_SLUGS = listOf(
        "linux", "debian", "ubuntu", "kali-linux", "arch-linux", "fedora", "alpine-linux",
        "gentoo", "linux-mint", "pop-os", "nixos", "manjaro", "opensuse", "elementary-os",
        "raspberry-pi", "proxmox", "docker", "terminal", "vscode", "blender", "gimp",
        "kdenlive", "firefox", "chromium", "steam", "retroarch", "kodi", "vlc",
        "obs-studio", "github", "gitlab", "python", "android", "nextcloud", "plex"
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun show(
        activity: Activity,
        scope: CoroutineScope,
        def: DistroDefinition,
        prefs: PrefsStore,
        aliasManager: AliasManager,
        onUpdated: () -> Unit
    ) {
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val iconFile = AliasManager.customIconFile(activity, def.id)
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        var selectedBitmap: Bitmap? = if (iconFile.isFile) runCatching { decodeCappedFile(iconFile) }.getOrNull() else null
        var selectedUrl: String = cfg.customIconUrl
        var resetToDefault = false

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        val previewRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val previewImg = ImageView(activity).apply {
            if (selectedBitmap != null) setImageBitmap(selectedBitmap) else setImageResource(def.iconResId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) }
        }
        val nameInput = EditText(activity).apply {
            hint = "Custom icon & launcher name"
            setText(cfg.customLabel.ifBlank { def.displayName })
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        previewRow.addView(previewImg)
        previewRow.addView(nameInput)
        root.addView(previewRow)

        val searchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        val searchInput = EditText(activity).apply {
            hint = "Search online icon (e.g. debian, blender, terminal) or paste PNG URL"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val searchBtn = Button(activity).apply {
            text = "Find"
            isAllCaps = false
        }
        searchRow.addView(searchInput)
        searchRow.addView(searchBtn)
        root.addView(searchRow)

        val statusTv = TextView(activity).apply {
            text = "Tap any online icon below to apply it, or paste a direct PNG URL."
            textSize = 11.5f
            setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(statusTv)

        val resultsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val resultsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88))
            addView(resultsRow)
        }
        root.addView(resultsScroll)

        fun addCandidateTile(label: String, url: String, bmp: Bitmap) {
            val tile = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setBackgroundColor(Color.parseColor(DatumTokens.HEX_PLATE))
                layoutParams = LinearLayout.LayoutParams(dp(74), dp(80)).apply { marginEnd = dp(8) }
                setOnClickListener {
                    selectedBitmap = bmp
                    selectedUrl = url
                    resetToDefault = false
                    previewImg.setImageBitmap(bmp)
                    statusTv.text = "Selected online icon: $label"
                }
            }
            tile.addView(ImageView(activity).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            })
            tile.addView(TextView(activity).apply {
                text = label.take(10)
                textSize = 10f
                maxLines = 1
                setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            })
            resultsRow.addView(tile)
        }

        fun runOnlineSearch(queryRaw: String) {
            val q = queryRaw.trim()
            resultsRow.removeAllViews()
            statusTv.text = "Loading online icons..."
            scope.launch(Dispatchers.IO) {
                val candidates = linkedMapOf<String, String>()
                if (q.startsWith("http://") || q.startsWith("https://")) {
                    candidates["custom"] = q
                } else {
                    val slug = q.lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-')
                    if (slug.isNotBlank()) {
                        candidates[slug] = "$CDN_BASE$slug.png"
                        candidates["$slug-linux"] = "$CDN_BASE$slug-linux.png"
                        POPULAR_SLUGS.filter { it.contains(slug) }.forEach { s ->
                            candidates[s] = "$CDN_BASE$s.png"
                        }
                    } else {
                        POPULAR_SLUGS.take(12).forEach { s -> candidates[s] = "$CDN_BASE$s.png" }
                    }
                }
                var found = 0
                for ((label, url) in candidates.entries.take(12)) {
                    val bmp = fetchBitmap(url) ?: continue
                    found++
                    withContext(Dispatchers.Main) { addCandidateTile(label, url, bmp) }
                }
                withContext(Dispatchers.Main) {
                    statusTv.text = if (found > 0) "Found $found online icon(s). Tap one to select." else "No icon matched '$q'. Try 'debian', 'linux', 'terminal', 'blender', or paste a PNG URL."
                }
            }
        }

        searchBtn.setOnClickListener { runOnlineSearch(searchInput.text.toString()) }

        val extraRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        val btnReset = Button(activity).apply {
            text = "Reset Icon"
            isAllCaps = false
            setOnClickListener {
                selectedBitmap = null
                selectedUrl = ""
                resetToDefault = true
                previewImg.setImageResource(def.iconResId)
                statusTv.text = "Reset to built-in ${def.displayName} icon."
            }
        }
        val hasManifestAlias = def.aliasClass.isNotBlank()
        val pinHomeShortcut: (String) -> Unit = { label ->
            val launchIntent = android.content.Intent(
                activity,
                com.entropic.linux.ui.trampoline.DistroLaunchTrampolineActivity::class.java
            ).apply {
                action = android.content.Intent.ACTION_VIEW
                putExtra(com.entropic.linux.EntropicContracts.EXTRA_DISTRO_ID, def.id)
                // Per-install secret proving this shortcut was minted by us: the exported
                // trampoline only auto-starts ACTION_VIEW launches that carry it.
                putExtra(
                    com.entropic.linux.EntropicContracts.EXTRA_LAUNCH_TOKEN,
                    com.entropic.linux.EntropicContracts.pinnedLaunchToken(activity)
                )
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pinBmp = selectedBitmap
            val iconCompat = if (pinBmp != null) {
                androidx.core.graphics.drawable.IconCompat.createWithBitmap(pinBmp)
            } else {
                androidx.core.graphics.drawable.IconCompat.createWithResource(activity, def.iconResId)
            }
            val shortcut = androidx.core.content.pm.ShortcutInfoCompat.Builder(activity, "entropic_${def.id}")
                .setShortLabel(label.ifBlank { def.displayName })
                .setLongLabel(label.ifBlank { def.displayName })
                .setIcon(iconCompat)
                .setIntent(launchIntent)
                .build()
            val ok = runCatching {
                androidx.core.content.pm.ShortcutManagerCompat.requestPinShortcut(activity, shortcut, null)
            }.getOrDefault(false)
            Toast.makeText(
                activity,
                if (ok) "Pinned '$label' shortcut to Home screen." else "Launcher does not support pinned shortcuts.",
                Toast.LENGTH_LONG
            ).show()
        }

        val btnDrawerAlias = Button(activity).apply {
            text = if (hasManifestAlias) {
                if (cfg.aliasEnabled) "Hide Drawer Icon" else "Show in App Drawer"
            } else {
                "Pin Home Shortcut"
            }
            isAllCaps = false
        }
        btnDrawerAlias.setOnClickListener {
            if (hasManifestAlias) {
                // F15: read the persisted state — the dialog-open cfg snapshot goes stale
                // after the first toggle — and refresh the label from it, so repeated taps
                // keep flipping the real state instead of re-applying the first one.
                val nowEnabled = prefs.getDistroConfig(def.id, def.defaultDe).aliasEnabled
                val outcome = aliasManager.setAliasDesiredState(def.id, !nowEnabled)
                btnDrawerAlias.text = if (!nowEnabled) "Hide Drawer Icon" else "Show in App Drawer"
                Toast.makeText(activity, "App Drawer icon: $outcome", Toast.LENGTH_SHORT).show()
                onUpdated()
            } else {
                val label = nameInput.text.toString().trim().ifBlank { def.displayName }
                pinHomeShortcut(label)
            }
        }
        extraRow.addView(btnReset)
        extraRow.addView(btnDrawerAlias)
        root.addView(extraRow)

        val scroll = ScrollView(activity).apply { addView(root) }

        fun persistSelection(onPersisted: () -> Unit = {}): String {
            val label = nameInput.text.toString().trim().ifBlank { def.displayName }
            // PNG encode + prefs write (fsync + cross-process lock) + provider notify move
            // off the click thread; the label return stays synchronous.
            // R7-1: `show` receives a plain framework Activity, which is not a LifecycleOwner —
            // `activity.lifecycleScope` does not resolve and the module does not compile.
            // Use the caller-supplied scope (the same one runOnlineSearch uses) instead.
            scope.launch(Dispatchers.IO) {
                if (resetToDefault) {
                    runCatching { iconFile.delete() }
                } else {
                    val saveBmp = selectedBitmap
                    if (saveBmp != null) {
                        runCatching {
                            iconFile.parentFile?.mkdirs()
                            FileOutputStream(iconFile).use { fos ->
                                saveBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                            }
                        }
                    }
                }
                prefs.updateDistroConfig(def.id, def.defaultDe) {
                    it.copy(customLabel = label, customIconUrl = selectedUrl)
                }
                withContext(Dispatchers.Main) {
                    com.entropic.linux.runtime.EntropicUiCompanion.notifyProviderChanged(activity)
                    onUpdated()
                    // Confirm only once the write actually persisted — the old flow toasted
                    // "Saved" synchronously and could silently lose everything if the
                    // activity was destroyed before the coroutine dispatched.
                    onPersisted()
                }
            }
            return label
        }

        val positiveTitle = if (hasManifestAlias) "Save & Enable Drawer Icon" else "Save & Pin Shortcut"
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Customize ${def.displayName}")
            .setView(scroll)
            .setPositiveButton(positiveTitle) { _, _ ->
                // Route the confirmation through the persisted-completion callback: the
                // alias toggle and pin shortcut proceed only after the async write has
                // actually landed (pinning embeds the in-memory icon, so the ordering that
                // matters is the confirmation never preceding the persistence).
                val label = nameInput.text.toString().trim().ifBlank { def.displayName }
                persistSelection {
                    if (hasManifestAlias) {
                        val outcome = aliasManager.setAliasDesiredState(def.id, true)
                        Toast.makeText(activity, "Drawer icon: $outcome", Toast.LENGTH_LONG).show()
                    } else {
                        pinHomeShortcut(label)
                    }
                }
            }
            .setNeutralButton("Save Only") { _, _ ->
                persistSelection {
                    Toast.makeText(activity, "Saved custom icon & name.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()

        // R6-23: a destroyed activity must release this non-cancelable modal (the identical
        // pattern AdapterBuilderDialog uses) — otherwise it leaks its window (WindowLeaked)
        // and stays trapped on a dead activity.
        // R7-1: `show` receives a plain framework Activity — resolve the LifecycleOwner via a
        // safe cast (both current callers pass an AppCompatActivity, which is one); a plain
        // Activity simply skips the auto-dismiss instead of failing to compile.
        runCatching {
            val lifecycleOwner = activity as? androidx.lifecycle.LifecycleOwner ?: return@runCatching
            val destroyObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) {
                    runCatching { dialog.dismiss() }
                }
            }
            lifecycleOwner.lifecycle.addObserver(destroyObserver)
            dialog.setOnDismissListener {
                runCatching { lifecycleOwner.lifecycle.removeObserver(destroyObserver) }
            }
        }

        runOnlineSearch("")
    }

    private fun fetchBitmap(url: String): Bitmap? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "EntropicLinux/1.0.0 (Android; arm64-v8a)").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val bytes = resp.body?.bytes() ?: return@use null
            if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) return@use null
            decodeCappedBytes(bytes)
        }
    }.getOrNull()
}
