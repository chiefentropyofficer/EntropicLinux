package com.entropic.linux

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Process
import java.io.File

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
    const val DISPLAY_NUMBER = ":0"

    const val ACTION_SUSPEND_NODE = "com.entropic.linux.action.SUSPEND_NODE"
    const val ACTION_SHUTDOWN_ALL = "com.entropic.linux.action.SHUTDOWN_ALL"
    const val ACTION_OPEN_HOST_SETTINGS = "com.entropic.linux.action.OPEN_HOST_SETTINGS"
    const val EXTRA_HOST_SETTINGS_ACTION = "com.entropic.linux.HOST_SETTINGS_ACTION"
    const val EXTRA_WIFI_SSID = "com.entropic.linux.WIFI_SSID"
    const val EXTRA_WIFI_PASS = "com.entropic.linux.WIFI_PASS"
    const val EXTRA_RESTART_NOW = "com.entropic.linux.RESTART_NOW"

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

    /** Unique X11 display slot per distro so Linux abstract sockets @/tmp/.X11-unix/X<N> never collide */
    fun nodeDisplayNum(distroId: String): Int = when (distroId) {
        "devuan_excalibur" -> 10
        "debian_trixie" -> 11
        "ubuntu_lts" -> 12
        "debian_testing" -> 13
        "kali_arm64" -> 14
        "ubuntu_rolling" -> 15
        "elementary_pantheon" -> 16
        "mint_cinnamon" -> 17
        "void_glibc" -> 18
        "alpine_arm64" -> 19
        "arch_arm64" -> 20
        "parrot_arm64" -> 21
        "pop_cosmic" -> 22
        "chimera_arm64" -> 23
        "fedora_arm64" -> 24
        "opensuse_tumbleweed" -> 25
        "rocky_arm64" -> 26
        "alma_arm64" -> 27
        "oracle_arm64" -> 28
        "void_musl" -> 29
        "gentoo_openrc" -> 30
        "nixos_arm64" -> 31
        else -> 32 + ((distroId.hashCode() and 0x7FFFFFFF) % 40)
    }

    fun nodeDisplayString(distroId: String): String = ":${nodeDisplayNum(distroId)}"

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

    /** Atomic cross-process text writer (temp file + rename) to prevent truncated reads across :session/:display/UI. */
    fun writeTextAtomic(target: File, content: String) {
        runCatching {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${target.name}.tmp.${Process.myPid()}.${Thread.currentThread().id}")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    /** Returns true only if the specific [distroId] hydrant is currently booting, running, or suspended. */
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
