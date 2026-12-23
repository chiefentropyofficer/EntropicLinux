package com.entropic.linux.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.PrefsStore

class DistroContentProvider : ContentProvider() {

    private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(EntropicContracts.PROVIDER_AUTHORITY, "distros", CODE_ALL_DISTROS)
        addURI(EntropicContracts.PROVIDER_AUTHORITY, "distros/*", CODE_SINGLE_DISTRO)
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

        val cursor = MatrixCursor(COLUMNS)
        for (def in rows) {
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            val fsReady = EntropicContracts.isDistroFilesystemReady(ctx, def.id)
            val deployed = cfg.isDeployed && fsReady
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
                    def.summary
                )
            )
        }
        return cursor
    }

    override fun getType(uri: Uri): String? = when (uriMatcher.match(uri)) {
        CODE_ALL_DISTROS -> "vnd.android.cursor.dir/vnd.com.entropic.linux.distro"
        CODE_SINGLE_DISTRO -> "vnd.android.cursor.item/vnd.com.entropic.linux.distro"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("EntropicLinux provider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("EntropicLinux provider is read-only")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("EntropicLinux provider is read-only")

    companion object {
        private const val CODE_ALL_DISTROS = 1
        private const val CODE_SINGLE_DISTRO = 2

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
            "summary"
        )
    }
}
