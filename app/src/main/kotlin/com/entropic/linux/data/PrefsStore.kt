package com.entropic.linux.data

import android.content.Context
import com.entropic.linux.EntropicContracts
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

class PrefsStore(private val context: Context) {

    /**
     * F8b: renders call getDistroConfig() many times per pass (the console paid 18+ locked
     * file read+parse round-trips per render). Memoize parsed configs per distro and
     * revalidate each hit against the state file's (mtime, length): the file stays the
     * source of truth and every write — from this process or :session/:display — changes
     * the stamp and invalidates the entry. updateDistroConfig() writes through.
     */
    private class CachedDistroConfig(val mtime: Long, val len: Long, val cfg: DistroRuntimeConfig)
    private val distroConfigCache = HashMap<String, CachedDistroConfig>()

    private val stateFile: File
        get() = File(EntropicContracts.configDir(context), EntropicContracts.FILE_STATE_JSON)

    private val backupFile: File
        get() = File(EntropicContracts.configDir(context), "${EntropicContracts.FILE_STATE_JSON}.bak")

    private val lockFile: File
        get() = File(EntropicContracts.configDir(context), "${EntropicContracts.FILE_STATE_JSON}.lock")

    private inline fun <T> withCrossProcessLock(block: () -> T): T = synchronized(LOCK) {
        val depth = LOCK_DEPTH.get() ?: 0
        if (depth > 0) {
            return block()
        }
        LOCK_DEPTH.set(depth + 1)
        try {
            lockFile.parentFile?.mkdirs()
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    block()
                }
            }
        } finally {
            LOCK_DEPTH.set(depth)
        }
    }

    private fun readRootUnlocked(): JSONObject {
        if (stateFile.isFile && stateFile.length() > 0L) {
            runCatching { return JSONObject(stateFile.readText()) }
        }
        if (backupFile.isFile && backupFile.length() > 0L) {
            runCatching { return JSONObject(backupFile.readText()) }
        }
        return JSONObject()
    }

    private fun readRoot(): JSONObject = withCrossProcessLock { readRootUnlocked() }

    /**
     * Writes the state JSON durably and returns the file stamp (mtime, length) of the
     * LANDED write, captured while the cross-process flock is still held.
     *
     * R15 (audit F-18): updateDistroConfig used to re-stat the file AFTER
     * writeRootUnlocked returned; a cross-process write landing in that gap stamped
     * the OTHER writer's file with THIS writer's cached config object — a stale cache
     * hit until the next file change. Capturing the stamp inside the lock (callers of
     * this function run under withCrossProcessLock, so no other respecting writer can
     * interleave) makes the seed stamp provably ours. Null means the write failed
     * outright (last-resort direct write also failed).
     */
    private fun writeRootUnlocked(root: JSONObject): Pair<Long, Long>? {
        val parent = stateFile.parentFile ?: EntropicContracts.configDir(context)
        val payload = root.toString(2).toByteArray(Charsets.UTF_8)
        val tmp = File(parent, "${EntropicContracts.FILE_STATE_JSON}.tmp.${android.os.Process.myPid()}.${Thread.currentThread().id}")
        FileOutputStream(tmp).use { fos ->
            fos.write(payload)
            fos.fd.sync()
        }
        if (stateFile.isFile && stateFile.length() > 0L) {
            runCatching { stateFile.copyTo(backupFile, overwrite = true) }
        }
        if (!tmp.renameTo(stateFile)) {
            val bakTmp = File(parent, "${EntropicContracts.FILE_STATE_JSON}.retry.${android.os.Process.myPid()}")
            if (tmp.renameTo(bakTmp) && bakTmp.renameTo(stateFile)) {
                return stampOfLandedWrite()
            }
            // Last-resort direct write: the old flow deleted the tmp and returned normally,
            // so callers believed the state had persisted while the previous file resurfaced
            // (deployed flags, demotions and crash counters silently reverted).
            val directOk = runCatching {
                FileOutputStream(stateFile).use { fos ->
                    fos.write(payload)
                    fos.fd.sync()
                }
                true
            }.getOrDefault(false)
            runCatching { tmp.delete() }
            runCatching { bakTmp.delete() }
            if (!directOk) {
                android.util.Log.e("EntropicPrefs", "State write failed for ${stateFile.absolutePath}")
                return null
            }
        }
        return stampOfLandedWrite()
    }

    private fun stampOfLandedWrite(): Pair<Long, Long> =
        if (stateFile.isFile) Pair(stateFile.lastModified(), stateFile.length()) else Pair(0L, 0L)

    private fun writeRoot(root: JSONObject) = withCrossProcessLock { writeRootUnlocked(root) }

    fun getGlobalSettings(): GlobalSettings = withCrossProcessLock {
        parseGlobalSettings(readRootUnlocked())
    }

    private fun parseGlobalSettings(root: JSONObject): GlobalSettings {
        val g = root.optJSONObject("global") ?: return GlobalSettings()
        return GlobalSettings(
            customRegistryUrl = g.optString("custom_registry_url", ""),
            remoteRegistryEtag = g.optString("remote_registry_etag", ""),
            showExpandableDistros = g.optBoolean("show_expandable_distros", false),
            pendingAliasSync = g.optBoolean("pending_alias_sync", false),
            childProcessGuardAck = g.optBoolean("child_process_guard_ack", false),
            magicOsBatteryAck = g.optBoolean("magicos_battery_ack", false),
            activeDistroId = g.optString("active_distro_id", "devuan_excalibur"),
            onboardingComplete = g.optBoolean("onboarding_complete", false),
            saveLogsEnabled = g.optBoolean("save_logs_enabled", false),
            logFolderUri = g.optString("log_folder_uri", ""),
            logFolderPath = g.optString("log_folder_path", ""),
            hardwareBaselineSummary = g.optString("hw_baseline_summary", "")
        )
    }

    fun updateGlobalSettings(transform: (GlobalSettings) -> GlobalSettings): GlobalSettings = withCrossProcessLock {
        val root = readRootUnlocked()
        val updated = transform(parseGlobalSettings(root))
        val g = JSONObject().apply {
            put("custom_registry_url", updated.customRegistryUrl)
            put("remote_registry_etag", updated.remoteRegistryEtag)
            put("show_expandable_distros", updated.showExpandableDistros)
            put("pending_alias_sync", updated.pendingAliasSync)
            put("child_process_guard_ack", updated.childProcessGuardAck)
            put("magicos_battery_ack", updated.magicOsBatteryAck)
            put("active_distro_id", updated.activeDistroId)
            put("onboarding_complete", updated.onboardingComplete)
            put("save_logs_enabled", updated.saveLogsEnabled)
            put("log_folder_uri", updated.logFolderUri)
            put("log_folder_path", updated.logFolderPath)
            put("hw_baseline_summary", updated.hardwareBaselineSummary)
        }
        root.put("global", g)
        writeRootUnlocked(root)
        updated
    }

    fun getDistroConfig(distroId: String, defaultDe: DesktopFlavor = DesktopFlavor.XFCE): DistroRuntimeConfig {
        val key = "$distroId|${defaultDe.wireValue}"
        val stateF = stateFile
        // Stat BEFORE reading: a racing writer can only leave a stale stamp (costing one
        // extra re-read), never a stale cache hit.
        val mtime = if (stateF.isFile) stateF.lastModified() else 0L
        val len = if (stateF.isFile) stateF.length() else 0L
        synchronized(LOCK) {
            val hit = distroConfigCache[key]
            if (hit != null && hit.mtime == mtime && hit.len == len) return hit.cfg
        }
        val distrosObj = readRoot().optJSONObject("distros")
        val d = distrosObj?.optJSONObject(distroId)
        if (d == null) {
            val defaults = DistroRuntimeConfig(distroId = distroId, deFlavor = defaultDe)
            synchronized(LOCK) { distroConfigCache[key] = CachedDistroConfig(mtime, len, defaults) }
            return defaults
        }

        val pipeWire = d.optString("gpu_pipe", "")
            .ifBlank { d.optString("gpu_backend", GpuPipe.TURNIP_ZINK.wireValue) }
        val latchedWire = d.optString("latched_pipe", "")
        val demotedSet = buildSet {
            val arr = d.optJSONArray("demoted_pipes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val token = arr.optString(i)
                    if (token.isNotBlank()) add(GpuPipe.fromWire(token))
                }
            }
        }

        val customMounts = buildList {
            val arr = d.optJSONArray("custom_mounts")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val hp = o.optString("host_path", "").trim()
                    val mn = o.optString("mount_name", "").trim()
                    if (hp.isNotBlank() && mn.isNotBlank()) {
                        add(FolderMountRule(hp, MountTargetRoot.fromWire(o.optString("target_root", "mnt")), mn))
                    }
                }
            }
        }

        val isDeployed = d.optBoolean("is_deployed", false)
        val defaultGuiTier = if (isDeployed) GuiTier.THIN else GuiTier.ENTROPIC

        return DistroRuntimeConfig(
            distroId = distroId,
            isDeployed = isDeployed,
            aliasEnabled = d.optBoolean("alias_enabled", false),
            runtimeEngine = RuntimeEngine.fromWire(d.optString("runtime_engine", RuntimeEngine.PROOT.wireValue)),
            uprootVerified = d.optBoolean("uproot_verified", false),
            useOverlayUpper = d.optBoolean("use_overlay_upper", true),
            deFlavor = DesktopFlavor.fromWire(d.optString("de_flavor", defaultDe.wireValue)),
            guiTier = GuiTier.fromWire(d.optString("gui_tier", defaultGuiTier.wireValue)),
            guiWmSafe = d.optBoolean("gui_wm_safe", defaultGuiTier != GuiTier.FAT),
            vramBudgetMb = d.optInt("vram_budget_mb", 0).coerceIn(0, 4096),
            vramEnforcement = VramEnforcement.fromWire(d.optString("vram_enforcement", VramEnforcement.ADVISORY.wireValue)),
            gpuPipe = GpuPipe.fromWire(pipeWire),
            gpuAutoSelect = d.optBoolean("gpu_auto_select", true),
            latchedPipe = latchedWire.takeIf { it.isNotBlank() }?.let { GpuPipe.fromWire(it) },
            demotedPipes = demotedSet,
            probeFingerprint = d.optString("probe_fingerprint", ""),
            lastProbeRenderer = d.optString("last_probe_renderer", ""),
            launchMode = LaunchMode.fromWire(d.optString("launch_mode", LaunchMode.DESKTOP.wireValue)),
            displayDriver = DisplayDriver.fromWire(d.optString("display_driver", "auto")),
            latchedDisplayDriver = d.optString("latched_display_driver", "").takeIf { it.isNotBlank() }?.let { DisplayDriver.fromWire(it) },
            displayDriverSummary = d.optString("display_driver_summary", ""),
            forceNativeResOnSoftware = d.optBoolean("force_native_res_on_software", false),
            vaapiEnabled = d.optBoolean("vaapi_enabled", true),
            pinPerfCores = d.optBoolean("pin_perf_cores", true),
            dri3DisablePresentWaitFence = d.optBoolean("dri3_disable_wait_fence", false),
            vkWsiSoftwarePresent = d.optBoolean("vk_wsi_sw_present", false),
            prootNoSeccomp = d.optBoolean("proot_no_seccomp", false),
            mesaPinnedTag = d.optString("mesa_pinned_tag", "latest"),
            installedMesaTag = d.optString("installed_mesa_tag", ""),
            installedPanvkTag = d.optString("installed_panvk_tag", ""),
            displayWidth = d.optInt("display_width", 1920),
            displayHeight = d.optInt("display_height", 1080),
            displayDpi = d.optInt("display_dpi", 120),
            displayOrientation = d.optString("display_orientation", "landscape").let { if (it == "portrait") "portrait" else "landscape" },
            audioBufferMs = d.optInt("audio_buffer_ms", 50).coerceIn(30, 120),
            localRootfsPath = d.optString("local_rootfs_path", ""),
            localMesaPath = d.optString("local_mesa_path", ""),
            localPanvkPath = d.optString("local_panvk_path", ""),
            lastError = d.optString("last_error", ""),
            customLabel = d.optString("custom_label", ""),
            customIconUrl = d.optString("custom_icon_url", ""),
            customMounts = customMounts
        ).also { cfg ->
            synchronized(LOCK) { distroConfigCache[key] = CachedDistroConfig(mtime, len, cfg) }
        }
    }

    fun updateDistroConfig(
        distroId: String,
        defaultDe: DesktopFlavor = DesktopFlavor.XFCE,
        transform: (DistroRuntimeConfig) -> DistroRuntimeConfig
    ): DistroRuntimeConfig = withCrossProcessLock {
        val root = readRootUnlocked()
        val distrosObj = root.optJSONObject("distros") ?: JSONObject().also { root.put("distros", it) }
        val existingObj = distrosObj.optJSONObject(distroId)
        val preservedSigkills = existingObj?.optJSONArray("sigkill_timestamps") ?: JSONArray()
        val preservedHealRules = existingObj?.optJSONArray("heal_attempted_rules") ?: JSONArray()
        val preservedHealFp = existingObj?.optString("heal_fingerprint", "").orEmpty()

        val updated = transform(getDistroConfig(distroId, defaultDe))
        val mountsArr = JSONArray().apply {
            updated.customMounts.forEach { m ->
                put(JSONObject().apply {
                    put("host_path", m.hostPath)
                    put("target_root", m.targetRoot.wire)
                    put("mount_name", m.safeMountName())
                })
            }
        }
        val demotedArr = JSONArray().apply {
            updated.demotedPipes.forEach { put(it.wireValue) }
        }
        val d = JSONObject().apply {
            put("is_deployed", updated.isDeployed)
            put("alias_enabled", updated.aliasEnabled)
            put("runtime_engine", updated.runtimeEngine.wireValue)
            put("uproot_verified", updated.uprootVerified)
            put("use_overlay_upper", updated.useOverlayUpper)
            put("de_flavor", updated.deFlavor.wireValue)
            put("gui_tier", updated.guiTier.wireValue)
            put("gui_wm_safe", updated.guiWmSafe)
            put("vram_budget_mb", updated.vramBudgetMb)
            put("vram_enforcement", updated.vramEnforcement.wireValue)
            put("gpu_pipe", updated.gpuPipe.wireValue)
            put("gpu_backend", updated.gpuPipe.wireValue)
            put("gpu_auto_select", updated.gpuAutoSelect)
            put("latched_pipe", updated.latchedPipe?.wireValue.orEmpty())
            put("demoted_pipes", demotedArr)
            put("probe_fingerprint", updated.probeFingerprint)
            put("last_probe_renderer", updated.lastProbeRenderer)
            put("launch_mode", updated.launchMode.wireValue)
            put("display_driver", updated.displayDriver.wireValue)
            put("latched_display_driver", updated.latchedDisplayDriver?.wireValue.orEmpty())
            put("display_driver_summary", updated.displayDriverSummary)
            put("force_native_res_on_software", updated.forceNativeResOnSoftware)
            put("vaapi_enabled", updated.vaapiEnabled)
            put("pin_perf_cores", updated.pinPerfCores)
            put("dri3_disable_wait_fence", updated.dri3DisablePresentWaitFence)
            put("vk_wsi_sw_present", updated.vkWsiSoftwarePresent)
            put("proot_no_seccomp", updated.prootNoSeccomp)
            put("mesa_pinned_tag", updated.mesaPinnedTag)
            put("installed_mesa_tag", updated.installedMesaTag)
            put("installed_panvk_tag", updated.installedPanvkTag)
            put("display_width", updated.displayWidth)
            put("display_height", updated.displayHeight)
            put("display_dpi", updated.displayDpi)
            put("display_orientation", if (updated.displayOrientation == "portrait") "portrait" else "landscape")
            put("audio_buffer_ms", updated.audioBufferMs)
            put("local_rootfs_path", updated.localRootfsPath)
            put("local_mesa_path", updated.localMesaPath)
            put("local_panvk_path", updated.localPanvkPath)
            put("last_error", updated.lastError)
            put("custom_label", updated.customLabel)
            put("custom_icon_url", updated.customIconUrl)
            put("custom_mounts", mountsArr)
            put("sigkill_timestamps", preservedSigkills)
            put("heal_attempted_rules", preservedHealRules)
            put("heal_fingerprint", preservedHealFp)
        }
        distrosObj.put(distroId, d)
        val landedStamp = writeRootUnlocked(root)
        // F8b: write-through — the transform result is exactly what the file now holds, so
        // seed the cache with the fresh stamp instead of forcing the next read to re-parse.
        // R15 (audit F-18): the stamp comes from INSIDE the locked write (see
        // writeRootUnlocked) — a re-stat here could observe a racing cross-process
        // writer's file and pin this writer's config object to the wrong stamp.
        if (landedStamp != null) {
            synchronized(LOCK) {
                distroConfigCache["$distroId|${defaultDe.wireValue}"] =
                    CachedDistroConfig(landedStamp.first, landedStamp.second, updated)
            }
        }
        updated
    }

    fun snapshotDistroConfig(distroId: String): String? = withCrossProcessLock {
        readRootUnlocked().optJSONObject("distros")?.optJSONObject(distroId)?.toString()
    }

    fun restoreDistroConfig(distroId: String, snapshotJson: String): Boolean = withCrossProcessLock {
        val parsed = runCatching { JSONObject(snapshotJson) }.getOrNull() ?: return false
        val root = readRootUnlocked()
        val distrosObj = root.optJSONObject("distros") ?: JSONObject().also { root.put("distros", it) }
        distrosObj.put(distroId, parsed)
        writeRootUnlocked(root)
        true
    }

    fun getAttemptedHealRules(distroId: String, fingerprint: String): Set<String> = withCrossProcessLock {
        val d = readRootUnlocked().optJSONObject("distros")?.optJSONObject(distroId) ?: return emptySet()
        if (d.optString("heal_fingerprint", "") != fingerprint) return emptySet()
        val arr = d.optJSONArray("heal_attempted_rules") ?: return emptySet()
        buildSet {
            for (i in 0 until arr.length()) {
                val r = arr.optString(i)
                if (r.isNotBlank()) add(r)
            }
        }
    }

    fun recordAttemptedHealRules(distroId: String, fingerprint: String, ruleIds: Collection<String>) = withCrossProcessLock {
        val root = readRootUnlocked()
        val distrosObj = root.optJSONObject("distros") ?: JSONObject().also { root.put("distros", it) }
        val d = distrosObj.optJSONObject(distroId) ?: JSONObject().also { distrosObj.put(distroId, it) }
        val existing = if (d.optString("heal_fingerprint", "") == fingerprint) {
            val prev = d.optJSONArray("heal_attempted_rules")
            buildSet {
                if (prev != null) {
                    for (i in 0 until prev.length()) {
                        val s = prev.optString(i)
                        if (s.isNotBlank()) add(s)
                    }
                }
            }
        } else emptySet()
        val merged = JSONArray().apply { (existing + ruleIds).forEach { put(it) } }
        d.put("heal_fingerprint", fingerprint)
        d.put("heal_attempted_rules", merged)
        writeRootUnlocked(root)
    }

    fun clearAttemptedHealRules(distroId: String) {
        // R15 (audit F-18): block body — writeRootUnlocked now returns the landed
        // (time, inode) stamp; with an expression body this function's inferred
        // return type would become Pair<Long, Long>? and the non-local ?: return
        // below would no longer type-check.
        withCrossProcessLock {
            val root = readRootUnlocked()
            val d = root.optJSONObject("distros")?.optJSONObject(distroId) ?: return
            d.put("heal_attempted_rules", JSONArray())
            writeRootUnlocked(root)
        }
    }

    fun latchResolvedPipe(
        distroId: String,
        pipe: GpuPipe,
        renderer: String,
        fingerprint: String,
        defaultDe: DesktopFlavor = DesktopFlavor.XFCE
    ): DistroRuntimeConfig = updateDistroConfig(distroId, defaultDe) {
        it.copy(
            latchedPipe = pipe,
            gpuPipe = if (it.gpuAutoSelect) pipe else it.gpuPipe,
            lastProbeRenderer = renderer,
            probeFingerprint = fingerprint
        )
    }

    fun recordPipeDemotion(
        distroId: String,
        pipe: GpuPipe,
        reason: String,
        defaultDe: DesktopFlavor = DesktopFlavor.XFCE
    ): DistroRuntimeConfig = updateDistroConfig(distroId, defaultDe) {
        it.copy(
            demotedPipes = if (pipe == GpuPipe.SOFTWARE) it.demotedPipes else it.demotedPipes + pipe,
            latchedPipe = if (it.latchedPipe == pipe) null else it.latchedPipe,
            dri3DisablePresentWaitFence = false,
            vkWsiSoftwarePresent = false,
            lastError = reason
        )
    }

    fun clearPipeDemotions(
        distroId: String,
        newFingerprint: String,
        defaultDe: DesktopFlavor = DesktopFlavor.XFCE
    ): DistroRuntimeConfig = updateDistroConfig(distroId, defaultDe) {
        it.copy(
            demotedPipes = emptySet(),
            latchedPipe = null,
            probeFingerprint = newFingerprint
        )
    }

    fun recordRecentSigkill(distroId: String, windowMs: Long = 60_000L): Int = withCrossProcessLock {
        val now = System.currentTimeMillis()
        val root = readRootUnlocked()
        val distrosObj = root.optJSONObject("distros") ?: JSONObject().also { root.put("distros", it) }
        val d = distrosObj.optJSONObject(distroId) ?: JSONObject().also { distrosObj.put(distroId, it) }
        val prev = d.optJSONArray("sigkill_timestamps") ?: JSONArray()
        val kept = JSONArray()
        for (i in 0 until prev.length()) {
            val ts = prev.optLong(i, 0L)
            if (ts > 0L && now - ts <= windowMs) kept.put(ts)
        }
        kept.put(now)
        d.put("sigkill_timestamps", kept)
        writeRootUnlocked(root)
        kept.length()
    }

    fun recentSigkillCount(distroId: String, windowMs: Long = 60_000L): Int = withCrossProcessLock {
        val now = System.currentTimeMillis()
        val arr = readRootUnlocked().optJSONObject("distros")
            ?.optJSONObject(distroId)
            ?.optJSONArray("sigkill_timestamps") ?: return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val ts = arr.optLong(i, 0L)
            if (ts > 0L && now - ts <= windowMs) count++
        }
        count
    }

    fun clearRecentSigkills(distroId: String) {
        // R15 (audit F-18): block body, same reason as clearAttemptedHealRules.
        withCrossProcessLock {
            val root = readRootUnlocked()
            val d = root.optJSONObject("distros")?.optJSONObject(distroId) ?: return
            d.put("sigkill_timestamps", JSONArray())
            writeRootUnlocked(root)
        }
    }

    fun recordCrashTombstone(distroId: String, engine: RuntimeEngine, exitCode: Int, stderrTail: String) {
        val file = File(EntropicContracts.logsDir(context), EntropicContracts.FILE_TOMBSTONE_JSON)
        val obj = JSONObject().apply {
            put("distro_id", distroId)
            put("engine", engine.wireValue)
            put("exit_code", exitCode)
            put("timestamp_ms", System.currentTimeMillis())
            put("stderr_tail", stderrTail.takeLast(4000))
        }
        EntropicContracts.writeTextAtomic(file, obj.toString(2))
    }

    fun consumeCrashTombstone(): JSONObject? {
        val file = File(EntropicContracts.logsDir(context), EntropicContracts.FILE_TOMBSTONE_JSON)
        if (!file.isFile) return null
        val parsed = runCatching { JSONObject(file.readText()) }.getOrNull()
        file.delete()
        return parsed
    }

    companion object {
        private val LOCK = Any()
        private val LOCK_DEPTH = ThreadLocal<Int>()
    }
}
