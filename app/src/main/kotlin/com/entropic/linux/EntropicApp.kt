package com.entropic.linux

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.RandomAccessFile
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet

object EntropicContracts {
    const val CHANNEL_SESSION = "entropic_session_channel"
    const val NOTIF_ID_SESSION = 4101

    const val ACTION_START_SESSION = "com.entropic.linux.action.START_SESSION"
    const val ACTION_STOP_SESSION = "com.entropic.linux.action.STOP_SESSION"
    const val ACTION_PAUSE_SESSION = "com.entropic.linux.action.PAUSE_SESSION"
    const val ACTION_RESUME_SESSION = "com.entropic.linux.action.RESUME_SESSION"
    const val ACTION_GRACEFUL_SHUTDOWN = "com.entropic.linux.action.GRACEFUL_SHUTDOWN"
    const val ACTION_SESSION_STATE_CHANGED = "com.entropic.linux.action.SESSION_STATE_CHANGED"
    const val EXTRA_SESSION_PHASE = "com.entropic.linux.SESSION_PHASE"
    const val ACTION_SELF_HEAL_EVENT = "com.entropic.linux.action.SELF_HEAL_EVENT"
    const val EXTRA_HEAL_SEVERITY = "com.entropic.linux.HEAL_SEVERITY"
    const val EXTRA_HEAL_TITLE = "com.entropic.linux.HEAL_TITLE"
    const val EXTRA_HEAL_MESSAGE = "com.entropic.linux.HEAL_MESSAGE"
    const val EXTRA_HEAL_ACTION = "com.entropic.linux.HEAL_ACTION"
    const val EXTRA_HEAL_LOG_TAIL = "com.entropic.linux.HEAL_LOG_TAIL"
    const val EXTRA_HEAL_EXIT_CODE = "com.entropic.linux.HEAL_EXIT_CODE"
    const val ACTION_RESTART_SAFE_MODE = "com.entropic.linux.action.RESTART_SAFE_MODE"
    const val ACTION_UPDATE_DISPLAY = "com.entropic.linux.action.UPDATE_DISPLAY"
    const val ACTION_UPDATE_CAMERA = "com.entropic.linux.action.UPDATE_CAMERA"
    const val EXTRA_CAMERA_LENS = "com.entropic.linux.CAMERA_LENS"

    const val EXTRA_DISTRO_ID = "com.entropic.linux.DISTRO_ID"
    const val EXTRA_LAUNCH_TOKEN = "com.entropic.linux.LAUNCH_TOKEN"
    const val EXTRA_SAFE_GRAPHICS = "com.entropic.linux.SAFE_GRAPHICS"
    const val EXTRA_FORCE_PROOT = "com.entropic.linux.FORCE_PROOT"
    const val EXTRA_OPEN_RECOVERY = "com.entropic.linux.OPEN_RECOVERY"
    const val EXTRA_START_TAB = "com.entropic.linux.START_TAB"
    const val EXTRA_UI_ACTION = "com.entropic.linux.UI_ACTION"

    const val UI_ACTION_LAUNCH = "LAUNCH"
    const val UI_ACTION_SAFE_2D = "SAFE_2D"
    const val UI_ACTION_SUSPEND = "SUSPEND"
    const val UI_ACTION_STOP = "STOP"
    const val UI_ACTION_OPEN_CONSOLE = "OPEN_CONSOLE"

    const val META_DISTRO_ID = "com.entropic.linux.DISTRO_ID"
    const val PROVIDER_AUTHORITY = "com.entropic.linux.provider"

    const val DIR_CONFIG = "config"
    const val DIR_CACHE = "cache"
    const val DIR_DISTROS = "distros"
    const val DIR_SCRATCH = "scratch"
    const val DIR_TMP = "tmp"
    const val DIR_LOGS = "logs"
    const val DIR_CONDUIT_REPO = "conduit_repo"

    const val FILE_STATE_JSON = "entropic_state.json"
    const val FILE_REMOTE_REGISTRY = "remote_registry.json"
    const val FILE_SESSION_LOG = "session_latest.log"
    const val FILE_TOMBSTONE_JSON = "last_crash.json"

    const val REL_ENTROPIC_TMP = "entropic"
    const val SOCKET_VAAPI = "termux-va.sock"
    const val PIPE_AUDIO_PCM = "audio.pcm"

    /**
     * Canonical /etc/asound.conf — the byte-exact contract shared by every Kotlin-side writer
     * (AutoHealEngine's RESTORE_AUDIO_CONFIG heal, RenderForensicsRunner's guest self-heal
     * script). The plug slave constrains the guest to S16_LE / 48000 Hz / stereo so
     * foreign-format guest audio never reaches the host AudioTrack FIFO raw.
     */
    const val CANONICAL_ASOUND_CONF = """pcm.entropic_fifo {
    type file
    slave.pcm "null"
    file "/tmp/entropic/audio.pcm"
    format "raw"
}
pcm.!default {
    type plug
    slave {
        pcm "entropic_fifo"
        format S16_LE
        rate 48000
        channels 2
    }
}
ctl.!default {
    type null
}
"""
    const val FILE_DISPLAY_ENV = "display.env"
    const val FILE_SESSION_PHASE = "session_phase.state"
    const val FILE_SESSION_PIDS = "session.pids"
    const val FILE_SHUTDOWN_FLAG = "shutdown.flag"
    const val FILE_NODES_STATE = "nodes_state.json"
    const val FILE_CONDUIT_ADAPTER = "conduit-adapter.json"
    const val FILE_CONDUIT_PREV = "conduit-adapter.prev.json"
    const val FILE_SILICON_BLUEPRINT = "silicon-blueprint.json"
    const val FILE_ELIMINATION_CHAMBER = "elimination-chamber.json"
    const val FILE_GLOVEBOX_SHM = "cube_glovebox.shm"
    const val FILE_WEB_AUTH_TOKEN = "web_auth.token"
    const val FILE_LAUNCH_TOKEN = "launch.token"
    const val WEB_AUTH_USER = "entropic"

    const val ACTION_SUSPEND_NODE = "com.entropic.linux.action.SUSPEND_NODE"
    const val ACTION_SHUTDOWN_ALL = "com.entropic.linux.action.SHUTDOWN_ALL"
    const val ACTION_OPEN_HOST_SETTINGS = "com.entropic.linux.action.OPEN_HOST_SETTINGS"
    const val EXTRA_HOST_SETTINGS_ACTION = "com.entropic.linux.HOST_SETTINGS_ACTION"
    const val EXTRA_WIFI_SSID = "com.entropic.linux.WIFI_SSID"
    const val EXTRA_WIFI_PASS = "com.entropic.linux.WIFI_PASS"
    // R8-3: the guest "open this app in Android" request (android-open.req, written by
    // entropic-x11-shell.c / entropic-wl-presentd.c) is proxied to the foreground
    // :display process over the same channel as the Wi-Fi/BT sheets.
    const val EXTRA_HOST_OPEN_PACKAGE = "com.entropic.linux.HOST_OPEN_PACKAGE"
    const val EXTRA_RESTART_NOW = "com.entropic.linux.RESTART_NOW"

    private val launchTokenLock = Any()

    /**
     * Per-install random secret minted into config/launch.token and embedded in pinned-shortcut
     * intents at pin time (DistroIconCustomizer). The exported trampoline accepts untrusted
     * ACTION_VIEW + EXTRA_DISTRO_ID launches only when the intent carries this token, so a
     * foreign app cannot blind-start a distro session; only shortcuts minted by this install can.
     */
    fun pinnedLaunchToken(context: Context): String = synchronized(launchTokenLock) {
        val tokenFile = File(configDir(context), FILE_LAUNCH_TOKEN)
        val existing = runCatching { tokenFile.readText().trim() }.getOrNull()
        if (!existing.isNullOrBlank() && existing.length == 64) return@synchronized existing
        val bytes = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val token = buildString { for (b in bytes) append(Integer.toHexString(b.toInt() and 0xff).padStart(2, '0')) }
        runCatching { writeTextAtomic(tokenFile, token) }
        token
    }

    fun configDir(context: Context): File = File(context.filesDir, DIR_CONFIG).apply { mkdirs() }
    fun cacheDirRoot(context: Context): File = File(context.filesDir, DIR_CACHE).apply { mkdirs() }
    fun distrosDir(context: Context): File = File(context.filesDir, DIR_DISTROS).apply { mkdirs() }
    fun scratchDir(context: Context, distroId: String): File =
        File(File(context.filesDir, DIR_SCRATCH), distroId).apply { mkdirs() }
    fun sharedTmpDir(context: Context): File = File(context.filesDir, DIR_TMP).apply { mkdirs() }
    fun entropicRuntimeDir(context: Context): File =
        File(sharedTmpDir(context), REL_ENTROPIC_TMP).apply { mkdirs() }
    fun logsDir(context: Context): File = File(context.filesDir, DIR_LOGS).apply { mkdirs() }
    fun conduitRepoDir(context: Context): File = File(context.filesDir, DIR_CONDUIT_REPO).apply { mkdirs() }

    /** Per-distro isolated hydrant directories (zero /tmp, /dev/shm, or X11 socket collisions) */
    fun nodeBaseDir(context: Context, distroId: String): File =
        File(File(context.filesDir, "nodes"), distroId).apply { mkdirs() }
    fun nodeTmpDir(context: Context, distroId: String): File =
        File(nodeBaseDir(context, distroId), DIR_TMP).apply { mkdirs() }
    fun nodeRuntimeDir(context: Context, distroId: String): File =
        File(nodeTmpDir(context, distroId), REL_ENTROPIC_TMP).apply { mkdirs() }
    fun nodeShmDir(context: Context, distroId: String): File =
        File(nodeBaseDir(context, distroId), "shm").apply { mkdirs() }

    /** Unique X11 display slot per distro so Linux abstract sockets @/tmp/.X11-unix/X<N> never collide.
     *  Re-indexed to the capability-tier order (Tier 1A 10-19, Tier 1B 20-24, Tier 2 25-26, Tier 3 27).
     *  Slots 28-31 are headroom for future catalog additions; 86-89 stay reserved for diagnostics. */
    fun nodeDisplayNum(distroId: String): Int = when (distroId) {
        "debian_trixie" -> 10
        "devuan_excalibur" -> 11
        "ubuntu_lts" -> 12
        "void_glibc" -> 13
        "arch_arm64" -> 14
        "opensuse_tumbleweed" -> 15
        "opensuse_leap" -> 16
        "debian_testing" -> 17
        "kali_arm64" -> 18
        "parrot_arm64" -> 19
        "ubuntu_rolling" -> 20
        "fedora_arm64" -> 21
        "rocky_arm64" -> 22
        "elementary_pantheon" -> 23
        "pop_cosmic" -> 24
        "alpine_arm64" -> 25
        "chimera_arm64" -> 26
        "gentoo_openrc" -> 27
        else -> 32 + ((distroId.hashCode() and 0x7FFFFFFF) % 40)
    }

    fun nodeDisplayString(distroId: String): String = ":${nodeDisplayNum(distroId)}"

    private val dynamicSlotLock = Any()

    /**
     * Collision-free display slot assignment for runtime code. The 18 cataloged distros
     * use their fixed static slots (10..27). ANY other id (e.g. a schema-4 remote registry
     * addition) is allocated ONCE from the free pool (32..71, then 72..85) and persisted
     * in config/display_slots.json: two unknown ids can never hash onto the same X11
     * display number, and X11 abstract sockets are kernel-global under proot, so a
     * collision would cross-talk two live distros or fail the second X server bind.
     * The pure [nodeDisplayNum] hash fallback stays for display-only labels.
     */
    fun displaySlotFor(context: Context, distroId: String): Int {
        val static = nodeDisplayNum(distroId)
        if (static in 10..31) return static // fixed catalog slot
        return dynamicDisplaySlotLocked(context, distroId)
    }

    private fun dynamicDisplaySlotLocked(context: Context, distroId: String): Int {
        synchronized(dynamicSlotLock) {
            val file = File(configDir(context), "display_slots.json")
            // Cross-process serialization of the whole read-modify-write: :session,
            // :display and the provider (main process) can all allocate concurrently —
            // the process-local lock alone let two of them read the same base map and
            // hand out the SAME slot (a kernel-global X11 abstract-socket collision).
            val lockFile = File(configDir(context), "display_slots.lock")
            return runCatching {
                RandomAccessFile(lockFile, "rw").use { raf ->
                    raf.channel.lock().use { allocateDynamicSlot(file, distroId) }
                }
            }.getOrElse {
                // Lock acquisition failed (unexpected): best-effort unlocked allocation.
                allocateDynamicSlot(file, distroId)
            }
        }
    }

    private fun allocateDynamicSlot(file: File, distroId: String): Int {
        // Fresh read on every allocation: :session and :display both assign slots and
        // must observe each other's persisted choices.
        val map = runCatching {
            val o = org.json.JSONObject(file.readText())
            val m = mutableMapOf<String, Int>()
            for (k in o.keys()) {
                val v = o.optInt(k, -1)
                if (v in 32..85) m[k] = v
            }
            m
        }.getOrDefault(mutableMapOf())
        map[distroId]?.let { return it }
        val used = mutableSetOf<Int>()
        (10..31).forEach { used += it } // static slots + reserved headroom + 86-89 diagnostics excluded by range
        used += map.values
        val free = (32..71).firstOrNull { it !in used }
            ?: (72..85).firstOrNull { it !in used }
            ?: run {
                // Pool exhausted: fall back to the pure hash (still avoids 10..31 and 86..89).
                return 32 + ((distroId.hashCode() and 0x7FFFFFFF) % 40)
            }
        map[distroId] = free
        runCatching {
            val o = org.json.JSONObject()
            for ((k, v) in map) o.put(k, v)
            writeTextAtomic(file, o.toString(2))
        }
        return free
    }

    fun distroRootDir(context: Context, distroId: String): File = File(distrosDir(context), distroId)
    fun distroBaseDir(context: Context, distroId: String): File = File(distroRootDir(context, distroId), "base")
    fun distroUpperDir(context: Context, distroId: String): File = File(distroRootDir(context, distroId), "upper")
    fun distroConduitDir(context: Context, distroId: String): File =
        File(distroRootDir(context, distroId), "conduit").apply { mkdirs() }
    fun distroStagingDir(context: Context, distroId: String): File = File(distrosDir(context), "$distroId.staging")

    fun isDistroFilesystemReady(context: Context, distroId: String): Boolean {
        val base = distroBaseDir(context, distroId)
        val profileConf = File(base, "etc/entropic/profile.conf")
        val shellBin = File(base, "bin/sh")
        return profileConf.isFile && (shellBin.exists() || File(base, "usr/bin/sh").exists())
    }

    fun isSessionProcessRunning(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val targetProcess = "${context.packageName}:session"
        return am.runningAppProcesses?.any { it.processName == targetProcess } == true
    }

    fun isDisplayProcessRunning(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val targetProcess = "${context.packageName}:display"
        return am.runningAppProcesses?.any { it.processName == targetProcess } == true
    }

    fun readSessionPhase(context: Context): String {
        val phaseFile = File(entropicRuntimeDir(context), FILE_SESSION_PHASE)
        if (!phaseFile.isFile) return "STOPPED"
        return runCatching { phaseFile.readText().trim().uppercase() }
            .getOrDefault("STOPPED")
            .ifBlank { "STOPPED" }
    }

    fun isSessionLive(context: Context): Boolean {
        if (!isSessionProcessRunning(context)) return false
        val phase = readSessionPhase(context)
        return phase != "STOPPED"
    }

    /**
     * Atomic cross-process text writer (temp file + rename) to prevent truncated reads
     * across :session/:display/UI. Returns whether the write LANDED: failures (ENOSPC,
     * EACCES, rename fallback failing) return false instead of throwing, the abandoned
     * tmp file is always deleted, and callers that must not proceed on a missing file
     * can react.
     */
    fun writeTextAtomic(target: File, content: String): Boolean =
        runCatching {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${target.name}.tmp.${Process.myPid()}.${Thread.currentThread().id}")
            try {
                tmp.writeText(content, Charsets.UTF_8)
                if (tmp.renameTo(target)) {
                    return@runCatching true
                }
                // Rename failed (target held open by a scanner on some OEMs): direct
                // write fallback — non-atomic, but a landed write beats a silent loss;
                // writeText throws on failure and lands in the outer runCatching -> false.
                target.writeText(content, Charsets.UTF_8)
                true
            } finally {
                // Delete the abandoned tmp on every path (a leaked tmp previously
                // accumulated in synth_proc/ and runtime dirs on write failures).
                if (tmp.exists()) tmp.delete()
            }
        }.getOrDefault(false)

    /** Returns true only if the specific [distroId] hydrant is currently booting, running, or suspended. */
    /**
     * R7-7: the launch-mode WIRE VALUE of this distro's live (non-STOPPED) node, or null.
     *
     * "Open Window" / quick-switcher / "Launch" lanes that stamp a cfg-derived
     * EXTRA_LAUNCH_MODE can cold-boot a live node that happens to be running in a
     * different mode (e.g. a Safe-2D DESKTOP node on a browser-mode distro after a
     * crash-tombstone heal): the service only hot-attaches when the override matches the
     * existing node's mode, so the live node is torn down and re-booted. Forwarding the
     * node's ACTUAL mode from nodes_state.json makes every such lane hot-attach instead.
     */
    fun liveNodeLaunchModeWire(context: Context, distroId: String): String? {
        val rtDir = entropicRuntimeDir(context)
        val nodesFile = File(rtDir, FILE_NODES_STATE)
        if (nodesFile.isFile) {
            runCatching {
                val root = org.json.JSONObject(nodesFile.readText())
                val arr = root.optJSONArray("nodes") ?: return@runCatching null
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("distro_id") == distroId) {
                        val ph = obj.optString("phase", "STOPPED").uppercase()
                        if (ph != "STOPPED") {
                            val m = obj.optString("launch_mode")
                            return@runCatching m.takeIf { it.isNotBlank() }
                        }
                    }
                }
                null
            }.getOrNull()?.let { return it }
        }
        val activeFile = File(rtDir, "active_session.json")
        if (activeFile.isFile) {
            return runCatching {
                val obj = org.json.JSONObject(activeFile.readText())
                if (obj.optString("distro_id") == distroId &&
                    obj.optString("session_phase", "STOPPED").uppercase() != "STOPPED"
                ) obj.optString("launch_mode").takeIf { it.isNotBlank() } else null
            }.getOrNull()
        }
        return null
    }

    fun isDistroLive(context: Context, distroId: String): Boolean {
        if (!isSessionLive(context)) return false
        val rtDir = entropicRuntimeDir(context)
        val nodesFile = File(rtDir, FILE_NODES_STATE)
        if (nodesFile.isFile) {
            val matched = runCatching {
                val root = org.json.JSONObject(nodesFile.readText())
                val arr = root.optJSONArray("nodes") ?: return@runCatching false
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("distro_id") == distroId) {
                        val ph = obj.optString("phase", "STOPPED").uppercase()
                        return@runCatching ph != "STOPPED"
                    }
                }
                false
            }.getOrNull()
            if (matched != null) return matched
        }
        val activeFile = File(rtDir, "active_session.json")
        if (activeFile.isFile) {
            return runCatching {
                val obj = org.json.JSONObject(activeFile.readText())
                obj.optString("distro_id") == distroId &&
                    obj.optString("session_phase", "STOPPED").uppercase() != "STOPPED"
            }.getOrDefault(false)
        }
        return false
    }

    fun currentProcessName(context: Context): String {
        val pid = Process.myPid()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName ?: context.packageName
    }

    private enum class CleanupPathVerdict { SAFE, NOT_FOUND, REJECTED }

    /**
     * Walks [relPath] segment-by-segment under [root] using POSIX lstat() exclusively.
     * Returns the resolved [File] ONLY if [root] and every directory component along [relPath]
     * is a real directory (never a symlink) on the same filesystem device (`st_dev`).
     */
    fun resolveSafeSubdirNoFollow(root: File, relPath: String): File? {
        val rootNorm = runCatching { root.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return null
        val rootStat = try {
            Os.stat(rootNorm.toString())
        } catch (_: Throwable) {
            return null
        }
        if (!OsConstants.S_ISDIR(rootStat.st_mode)) return null
        val rootDev = rootStat.st_dev
        val segments = relPath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return rootNorm.toFile()
        var cur = rootNorm
        for (seg in segments) {
            if (seg == "." || seg == "..") return null
            cur = cur.resolve(seg)
            val st = try {
                Os.lstat(cur.toString())
            } catch (_: Throwable) {
                return null
            }
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode) || st.st_dev != rootDev) {
                return null
            }
        }
        return cur.toFile()
    }

    private fun validateCleanupParents(normPath: Path, allowedRoot: File?): CleanupPathVerdict {
        val parent = normPath.parent ?: return CleanupPathVerdict.REJECTED
        if (allowedRoot != null) {
            val allowedNorm = runCatching { allowedRoot.toPath().toAbsolutePath().normalize() }.getOrNull()
                ?: return CleanupPathVerdict.REJECTED
            val allowedCanon = runCatching { allowedRoot.canonicalFile.toPath().normalize() }.getOrNull()
                ?: return CleanupPathVerdict.REJECTED
            val rootBase = when {
                normPath.startsWith(allowedNorm) -> allowedNorm
                normPath.startsWith(allowedCanon) -> allowedCanon
                else -> return CleanupPathVerdict.REJECTED
            }
            if (normPath == rootBase) return CleanupPathVerdict.REJECTED

            val rootStat = try {
                Os.stat(rootBase.toString())
            } catch (_: Throwable) {
                return CleanupPathVerdict.REJECTED
            }
            if (!OsConstants.S_ISDIR(rootStat.st_mode)) return CleanupPathVerdict.REJECTED
            val rootDev = rootStat.st_dev

            val rel = rootBase.relativize(normPath)
            if (rel.nameCount < 1) return CleanupPathVerdict.REJECTED

            // Walk every parent directory strictly between allowedRoot and target using lstat().
            // Reject immediately if ANY parent directory component is a symlink or crosses st_dev.
            var cur = rootBase
            for (i in 0 until rel.nameCount - 1) {
                val seg = rel.getName(i).toString()
                if (seg == "." || seg == "..") return CleanupPathVerdict.REJECTED
                cur = cur.resolve(seg)
                val st = try {
                    Os.lstat(cur.toString())
                } catch (e: ErrnoException) {
                    return if (e.errno == OsConstants.ENOENT) CleanupPathVerdict.NOT_FOUND else CleanupPathVerdict.REJECTED
                } catch (_: Throwable) {
                    return CleanupPathVerdict.REJECTED
                }
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode) || st.st_dev != rootDev) {
                    return CleanupPathVerdict.REJECTED
                }
            }

            // Defense-in-depth canonical prefix check on verified parent
            val parentCanon = runCatching { parent.toFile().canonicalFile.toPath().normalize() }.getOrNull()
                ?: return CleanupPathVerdict.REJECTED
            val resolvedNoFollow = parentCanon.resolve(normPath.fileName)
            if (!resolvedNoFollow.startsWith(allowedCanon) || resolvedNoFollow == allowedCanon) {
                return CleanupPathVerdict.REJECTED
            }
            return CleanupPathVerdict.SAFE
        }

        // No allowedRoot specified: walk all parent components from filesystem root and reject any symlinked parent.
        val fsRoot = normPath.root ?: return CleanupPathVerdict.REJECTED
        var cur = fsRoot
        for (i in 0 until parent.nameCount) {
            cur = cur.resolve(parent.getName(i))
            val st = try {
                Os.lstat(cur.toString())
            } catch (e: ErrnoException) {
                return if (e.errno == OsConstants.ENOENT) CleanupPathVerdict.NOT_FOUND else CleanupPathVerdict.REJECTED
            } catch (_: Throwable) {
                return CleanupPathVerdict.REJECTED
            }
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                return CleanupPathVerdict.REJECTED
            }
        }
        return CleanupPathVerdict.SAFE
    }

    /**
     * Symlink-safe, mount-boundary-safe recursive deletion.
     *
     * Kotlin's [File.deleteRecursively] follows symlinks via POSIX stat(), which causes
     * uninstalling or cleaning a Linux rootfs containing symlinks to /sdcard/DCIM, /sdcard/Download,
     * /sdcard/Documents, or /sdcard/Movies to delete the user's Android storage files.
     *
     * Safety invariants:
     *  - Refuses forbidden host/system paths and paths outside [allowedRoot] (when provided).
     *  - Walks every ancestor component via POSIX lstat() and rejects cleanup paths with symlinked parents.
     *  - Uses [Files.walkFileTree] with no-follow semantics plus POSIX lstat() + st_dev verification
     *    so symlinks are unlinked directly and filesystem/mount boundaries are never crossed.
     *  - Relaxes read-only directory permissions (0700) only on verified same-device real directories.
     */
    fun deleteTreeSafely(target: File, allowedRoot: File? = null): Boolean {
        val normPath = runCatching { target.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return false
        val pathStr = normPath.toString()
        if (pathStr == "/" ||
            pathStr == "/sdcard" || pathStr.startsWith("/sdcard/") ||
            pathStr == "/storage" || pathStr.startsWith("/storage/") ||
            pathStr == "/mnt" || pathStr.startsWith("/mnt/") ||
            pathStr == "/system" || pathStr.startsWith("/system/") ||
            pathStr == "/vendor" || pathStr.startsWith("/vendor/") ||
            pathStr == "/proc" || pathStr.startsWith("/proc/") ||
            pathStr == "/sys" || pathStr.startsWith("/sys/") ||
            pathStr == "/dev" || pathStr.startsWith("/dev/")
        ) {
            return false
        }

        when (validateCleanupParents(normPath, allowedRoot)) {
            CleanupPathVerdict.NOT_FOUND -> return true
            CleanupPathVerdict.REJECTED -> return false
            CleanupPathVerdict.SAFE -> Unit
        }

        val rootStat = try {
            Os.lstat(pathStr)
        } catch (e: ErrnoException) {
            return e.errno == OsConstants.ENOENT
        } catch (_: Throwable) {
            return false
        }

        if (OsConstants.S_ISLNK(rootStat.st_mode) || !OsConstants.S_ISDIR(rootStat.st_mode)) {
            return unlinkEntryNoFollow(pathStr)
        }

        val rootDev = rootStat.st_dev
        var allOk = true

        runCatching {
            Files.walkFileTree(
                normPath,
                EnumSet.noneOf(FileVisitOption::class.java),
                Int.MAX_VALUE,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val dirStr = dir.toString()
                        val st = try {
                            Os.lstat(dirStr)
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.ENOENT) allOk = false
                            return FileVisitResult.SKIP_SUBTREE
                        } catch (_: Throwable) {
                            allOk = false
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        if (attrs.isSymbolicLink || OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                            if (!unlinkEntryNoFollow(dirStr)) allOk = false
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        if (st.st_dev != rootDev) {
                            // Never descend across a filesystem / mount boundary.
                            allOk = false
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        if ((st.st_mode and 0x1C0) != 0x1C0) {
                            runCatching { Os.chmod(dirStr, (st.st_mode and 0x1FF) or 0x1C0) }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!unlinkEntryNoFollow(file.toString())) allOk = false
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException?): FileVisitResult {
                        if (exc is NoSuchFileException) return FileVisitResult.CONTINUE
                        val fileStr = file.toString()
                        val st = runCatching { Os.lstat(fileStr) }.getOrNull()
                        if (st != null && (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode))) {
                            if (!unlinkEntryNoFollow(fileStr)) allOk = false
                        } else {
                            allOk = false
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null && exc !is NoSuchFileException) allOk = false
                        if (!unlinkEntryNoFollow(dir.toString())) allOk = false
                        return FileVisitResult.CONTINUE
                    }
                }
            )
        }.onFailure {
            allOk = false
        }

        return allOk && runCatching {
            Os.lstat(pathStr)
            false
        }.getOrElse { err ->
            (err as? ErrnoException)?.errno == OsConstants.ENOENT
        }
    }

    private fun unlinkEntryNoFollow(absPath: String): Boolean {
        return try {
            Os.remove(absPath)
            true
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) {
                true
            } else {
                runCatching { Files.deleteIfExists(File(absPath).toPath()); true }.getOrDefault(false)
            }
        } catch (_: Throwable) {
            runCatching { Files.deleteIfExists(File(absPath).toPath()); true }.getOrDefault(false)
        }
    }
}

class EntropicApp : Application() {

    override fun onCreate() {
        super.onCreate()
        bootstrapDirectories()
        createNotificationChannels()
    }

    private fun bootstrapDirectories() {
        EntropicContracts.configDir(this)
        EntropicContracts.cacheDirRoot(this)
        EntropicContracts.distrosDir(this)
        EntropicContracts.sharedTmpDir(this)
        EntropicContracts.entropicRuntimeDir(this)
        EntropicContracts.logsDir(this)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val sessionChannel = NotificationChannel(
            EntropicContracts.CHANNEL_SESSION,
            getString(R.string.notif_channel_session_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_session_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(sessionChannel)
    }
}
