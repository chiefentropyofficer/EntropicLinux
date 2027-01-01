package com.entropic.linux.runtime

import android.content.Context
import android.system.Os
import com.entropic.linux.EntropicContracts
import java.io.File

/**
 * Direct-scanout display host coordinator in :session.
 * Prepares per-hydrant IPC directories, purges stale sockets/arenas, and coordinates guest
 * Xvfb + entropic-presentd v2 handoff to :display's native ASurfaceControl HWC engine.
 *
 * R7-P6a: this class previously carried ~60% dead surface from the legacy pre-per-node-host
 * world — an uncalled binder protocol (returned from onBind but never transacted on by any
 * client), startXServerIfAvailable/stopServer/isHostPrepared/pingServerOverBinder (the shared
 * runtime-path world), a companion @Volatile hostPrepared shared across ALL instances (so the
 * dead ping's answer was "any hydrant prepared"), and getters for the shared-dir sockets.
 * None of it had callers; the shared-path world lives on in EntropicContracts where it is
 * actually consumed. Only the hydrant lifecycle and the file-name contracts remain.
 */
class XlorieBridge(private val context: Context) {

    fun prepareHydrant(distroId: String, onLog: (String) -> Unit): Boolean {
        val nodeTmp = EntropicContracts.nodeTmpDir(context, distroId).apply { mkdirs() }
        val x11Unix = File(nodeTmp, ".X11-unix").apply { mkdirs() }
        val runtimeDir = EntropicContracts.nodeRuntimeDir(context, distroId).apply { mkdirs() }
        val devShmDir = EntropicContracts.nodeShmDir(context, distroId).apply { mkdirs() }
        runCatching { Os.chmod(nodeTmp.absolutePath, 0x3FF) }
        runCatching { Os.chmod(x11Unix.absolutePath, 0x3FF) }
        runCatching { Os.chmod(runtimeDir.absolutePath, 0x3FF) }
        runCatching { Os.chmod(devShmDir.absolutePath, 0x3FF) }

        val dispNum = EntropicContracts.displaySlotFor(context, distroId)
        File(nodeTmp, ".X$dispNum-lock").delete()
        File(x11Unix, "X$dispNum").delete()
        File(runtimeDir, SOCKET_FILE_NAME).delete()
        File(runtimeDir, DMABUF_SOCKET_FILE_NAME).delete()
        File(runtimeDir, STATE_HDR_FILE_NAME).delete()
        File(runtimeDir, "wayland-0").delete()
        File(runtimeDir, "wayland-0.lock").delete()
        File(runtimeDir, RING_FILE_NAME).delete()
        File(runtimeDir, "Xvfb_screen0").delete()
        File(devShmDir, "Xvfb_screen0").delete()
        File(devShmDir, ".entropic_sysv_v2").delete()
        File(devShmDir, ".entropic_sysv_v3").delete()
        devShmDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("entropic_seg_")) f.delete()
        }

        onLog("[DISPLAY] Hydrant '$distroId' ready (DISPLAY=:$dispNum, SCM_RIGHTS + MIT-SHM).")
        return true
    }

    fun cleanupHydrant(distroId: String, onLog: (String) -> Unit = {}) {
        val nodeTmp = EntropicContracts.nodeTmpDir(context, distroId)
        val runtimeDir = EntropicContracts.nodeRuntimeDir(context, distroId)
        val devShmDir = EntropicContracts.nodeShmDir(context, distroId)
        val dispNum = EntropicContracts.displaySlotFor(context, distroId)
        runCatching { File(nodeTmp, ".X$dispNum-lock").delete() }
        runCatching { File(File(nodeTmp, ".X11-unix"), "X$dispNum").delete() }
        runCatching { File(runtimeDir, SOCKET_FILE_NAME).delete() }
        runCatching { File(runtimeDir, DMABUF_SOCKET_FILE_NAME).delete() }
        runCatching { File(runtimeDir, STATE_HDR_FILE_NAME).delete() }
        runCatching { File(runtimeDir, "wayland-0").delete() }
        runCatching { File(runtimeDir, "wayland-0.lock").delete() }
        // R7-P6a: cleanup previously missed these that prepareHydrant deletes — the fb
        // ring, the Xvfb scratch, and the sysv arenas — so they lingered between sessions
        // of the same distro (harmless only because prepare re-deletes them).
        runCatching { File(runtimeDir, RING_FILE_NAME).delete() }
        runCatching { File(runtimeDir, "Xvfb_screen0").delete() }
        runCatching { File(devShmDir, "Xvfb_screen0").delete() }
        runCatching { File(devShmDir, ".entropic_sysv_v2").delete() }
        runCatching { File(devShmDir, ".entropic_sysv_v3").delete() }
        runCatching { devShmDir.listFiles()?.forEach { f -> if (f.name.startsWith("entropic_seg_")) f.delete() } }
        onLog("[DISPLAY] Hydrant '$distroId' display endpoints detached.")
    }

    companion object {
        const val RING_FILE_NAME = "entropic-fb.ring"
        const val SOCKET_FILE_NAME = "entropic-display.sock"
        const val DMABUF_SOCKET_FILE_NAME = "entropic-dmabuf.sock"
        const val STATE_HDR_FILE_NAME = "entropic-display.hdr"
    }
}
