package com.entropic.linux.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.entropic.linux.EntropicContracts
import com.entropic.linux.conduit.ConduitAdapterStore
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.deploy.AliasManager
import com.entropic.linux.runtime.EntropicSessionService
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only ContentProvider exposing deployed Linux distributions, live Hydrant telemetry,
 * and custom PNG icons to companion desktop launchers such as EntropicUI (`com.entropic.ui`).
 *
 * Schema v1.0.0 guarantees strict backward compatibility with the original 10 columns while
 * appending 10 live telemetry & customization columns.
 */
class DistroContentProvider : ContentProvider() {

    private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(EntropicContracts.PROVIDER_AUTHORITY, "distros", CODE_ALL_DISTROS)
        addURI(EntropicContracts.PROVIDER_AUTHORITY, "distros/*", CODE_SINGLE_DISTRO)
        addURI(EntropicContracts.PROVIDER_AUTHORITY, "icons/*", CODE_DISTRO_ICON)
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val catalog = DistroCatalog(ctx)
        val prefs = PrefsStore(ctx)

        val rows = when (uriMatcher.match(uri)) {
            CODE_ALL_DISTROS -> catalog.allDistros()
            CODE_SINGLE_DISTRO -> {
                val id = uri.lastPathSegment ?: return null
                listOfNotNull(catalog.findById(id))
            }
            else -> return null
        }

        val liveMap = readLiveHydrantMap(ctx)
        val cursor = MatrixCursor(COLUMNS)
        for (def in rows) {
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            val fsReady = EntropicContracts.isDistroFilesystemReady(ctx, def.id)
            val deployed = cfg.isDeployed && fsReady
            val live = liveMap[def.id]
            val isRunning = live != null &&
                live.phase != EntropicSessionService.PHASE_STOPPED &&
                live.phase != EntropicSessionService.PHASE_PAUSED
            val phase = live?.phase ?: EntropicSessionService.PHASE_STOPPED
            val adapterScore = if (deployed) {
                ConduitAdapterStore.loadPrimary(ctx, def.id)?.scorecard?.percentage ?: -1
            } else {
                -1
            }
            val iconFile = AliasManager.customIconFile(ctx, def.id)
            val customIconUri = if (iconFile.isFile && iconFile.length() > 0L) {
                "content://${EntropicContracts.PROVIDER_AUTHORITY}/icons/${def.id}"
            } else {
                ""
            }

            cursor.addRow(
                arrayOf<Any>(
                    def.id,
                    def.displayName,
                    def.tier.wireValue,
                    cfg.deFlavor.wireValue,
                    if (deployed) 1 else 0,
                    cfg.runtimeEngine.wireValue,
                    (cfg.latchedPipe ?: cfg.gpuPipe).wireValue,
                    ctx.packageName,
                    def.aliasClass,
                    def.summary,
                    // Extended v1.0.0 live telemetry & customization columns
                    if (isRunning) 1 else 0,
                    phase,
                    cfg.guiTier.wireValue,
                    EntropicContracts.nodeDisplayNum(def.id),
                    adapterScore,
                    cfg.customLabel,
                    customIconUri,
                    if (cfg.aliasEnabled) 1 else 0,
                    live?.pidCount ?: 0,
                    (live?.rssMb ?: 0L).toInt()
                )
            )
        }
        cursor.setNotificationUri(ctx.contentResolver, com.entropic.linux.runtime.EntropicUiCompanion.PROVIDER_DISTROS_URI)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uriMatcher.match(uri) != CODE_DISTRO_ICON) {
            throw FileNotFoundException("Unsupported URI: $uri")
        }
        if (mode != "r") {
            throw SecurityException("EntropicLinux icons provider is read-only")
        }
        val ctx = context ?: throw FileNotFoundException("Provider context unavailable")
        val distroId = uri.lastPathSegment?.trim().orEmpty()
        // Strict catalog allowlist prevents any path traversal attempt
        val catalog = DistroCatalog(ctx)
        if (distroId.isBlank() || catalog.findById(distroId) == null) {
            throw FileNotFoundException("Unknown distro icon id: $distroId")
        }
        val iconFile = AliasManager.customIconFile(ctx, distroId)
        val iconsDir = iconFile.parentFile
        val canonicalDir = runCatching { iconsDir?.canonicalPath }.getOrNull()
        val canonicalIcon = runCatching { iconFile.canonicalPath }.getOrNull()
        if (canonicalDir == null || canonicalIcon == null || !canonicalIcon.startsWith("$canonicalDir${File.separator}")) {
            throw SecurityException("Icon path escapes containment directory")
        }
        if (!iconFile.isFile || iconFile.length() <= 0L) {
            throw FileNotFoundException("No custom icon set for $distroId")
        }
        return ParcelFileDescriptor.open(iconFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when (uriMatcher.match(uri)) {
        CODE_ALL_DISTROS -> "vnd.android.cursor.dir/vnd.com.entropic.linux.distro"
        CODE_SINGLE_DISTRO -> "vnd.android.cursor.item/vnd.com.entropic.linux.distro"
        CODE_DISTRO_ICON -> "image/png"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("EntropicLinux provider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("EntropicLinux provider is read-only")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("EntropicLinux provider is read-only")

    private data class LiveNodeMeta(
        val phase: String,
        val pidCount: Int,
        val rssMb: Long
    )

    private fun readLiveHydrantMap(ctx: android.content.Context): Map<String, LiveNodeMeta> {
        if (!EntropicContracts.isSessionLive(ctx)) return emptyMap()
        val rtDir = EntropicContracts.entropicRuntimeDir(ctx)
        val nodesFile = File(rtDir, EntropicContracts.FILE_NODES_STATE)
        val out = LinkedHashMap<String, LiveNodeMeta>()
        if (nodesFile.isFile) {
            runCatching {
                val root = JSONObject(nodesFile.readText())
                val arr = root.optJSONArray("nodes") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("distro_id").orEmpty()
                    val ph = o.optString("phase", EntropicSessionService.PHASE_STOPPED).uppercase()
                    if (id.isNotBlank() && ph != EntropicSessionService.PHASE_STOPPED) {
                        out[id] = LiveNodeMeta(
                            phase = ph,
                            pidCount = o.optInt("pid_count", 0),
                            rssMb = o.optLong("rss_mb", 0L)
                        )
                    }
                }
            }
            return out
        }
        val activeFile = File(rtDir, EntropicSessionService.ACTIVE_STATE_FILE)
        if (activeFile.isFile) {
            runCatching {
                val o = JSONObject(activeFile.readText())
                val id = o.optString("distro_id").orEmpty()
                val ph = o.optString("session_phase", EntropicSessionService.PHASE_STOPPED).uppercase()
                if (id.isNotBlank() && ph != EntropicSessionService.PHASE_STOPPED) {
                    out[id] = LiveNodeMeta(phase = ph, pidCount = 0, rssMb = 0L)
                }
            }
        }
        return out
    }

    companion object {
        private const val CODE_ALL_DISTROS = 1
        private const val CODE_SINGLE_DISTRO = 2
        private const val CODE_DISTRO_ICON = 3

        val COLUMNS = arrayOf(
            "distro_id",
            "display_name",
            "tier",
            "de_flavor",
            "is_deployed",
            "runtime_engine",
            "gpu_backend",
            "launch_package",
            "launch_component",
            "summary",
            "is_running",
            "session_phase",
            "gui_tier",
            "display_slot",
            "adapter_score",
            "custom_label",
            "custom_icon_uri",
            "drawer_pinned",
            "pid_count",
            "rss_mb"
        )
    }
}
