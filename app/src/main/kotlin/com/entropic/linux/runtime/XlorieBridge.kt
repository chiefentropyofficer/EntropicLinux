package com.entropic.linux.runtime

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.system.Os
import com.entropic.linux.EntropicContracts
import java.io.File

/**
 * Direct-scanout display host coordinator in :session.
 * Prepares IPC directories, purges stale sockets/arenas, and coordinates guest Xvfb +
 * entropic-presentd v2 handoff to :display's native ASurfaceControl HWC engine.
 */
class XlorieBridge(private val context: Context) {

    val socketFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), SOCKET_FILE_NAME)

    val dmabufSocketFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), DMABUF_SOCKET_FILE_NAME)

    val stateHeaderFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), STATE_HDR_FILE_NAME)

    fun isNativeLibraryPresent(): Boolean =
        File(context.applicationInfo.nativeLibraryDir, "libentropic_hwc.so").isFile

    val binder: IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < CODE_PING || code > CODE_GET_X_CONN) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(INTERFACE_DESC)
            // CODE_SET_SURFACE is deliberately unimplemented (surface ownership lives in
            // :display's native engine): answer it with an explicit failure instead of a
            // success no-op so a caller can never mistake a silent drop for a real set.
            if (code == CODE_SET_SURFACE) {
                reply?.writeException(IllegalStateException("CODE_SET_SURFACE is not implemented by this host"))
                return true
            }
            reply?.writeNoException()
            if (code == CODE_PING) reply?.writeInt(if (hostPrepared) 1 else 0)
            if (code == CODE_GET_X_CONN) reply?.writeInt(0)
            return true
        }
    }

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

        hostPrepared = true
        onLog("[DISPLAY] Hydrant '$distroId' ready (DISPLAY=:$dispNum, SCM_RIGHTS + MIT-SHM).")
        return true
    }

    fun cleanupHydrant(distroId: String, onLog: (String) -> Unit = {}) {
        val nodeTmp = EntropicContracts.nodeTmpDir(context, distroId)
        val runtimeDir = EntropicContracts.nodeRuntimeDir(context, distroId)
        val dispNum = EntropicContracts.displaySlotFor(context, distroId)
        runCatching { File(nodeTmp, ".X$dispNum-lock").delete() }
        runCatching { File(File(nodeTmp, ".X11-unix"), "X$dispNum").delete() }
        runCatching { File(runtimeDir, SOCKET_FILE_NAME).delete() }
        runCatching { File(runtimeDir, DMABUF_SOCKET_FILE_NAME).delete() }
        runCatching { File(runtimeDir, STATE_HDR_FILE_NAME).delete() }
        runCatching { File(runtimeDir, "wayland-0").delete() }
        runCatching { File(runtimeDir, "wayland-0.lock").delete() }
        onLog("[DISPLAY] Hydrant '$distroId' display endpoints detached.")
    }

    fun startXServerIfAvailable(onLog: (String) -> Unit, distroRootfs: File? = null): Boolean {
        val sharedTmp = EntropicContracts.sharedTmpDir(context).apply { mkdirs() }
        val x11Unix = File(sharedTmp, ".X11-unix").apply { mkdirs() }
        val runtimeDir = EntropicContracts.entropicRuntimeDir(context).apply { mkdirs() }
        val devShmDir = File(context.filesDir, "runtime_shm").apply { mkdirs() }
        runCatching { Os.chmod(sharedTmp.absolutePath, 0x3FF) }
        runCatching { Os.chmod(x11Unix.absolutePath, 0x3FF) }
        runCatching { Os.chmod(runtimeDir.absolutePath, 0x3FF) }
        runCatching { Os.chmod(devShmDir.absolutePath, 0x3FF) }

        File(sharedTmp, ".X0-lock").delete()
        File(x11Unix, "X0").delete()
        socketFile.delete()
        dmabufSocketFile.delete()
        stateHeaderFile.delete()
        File(runtimeDir, RING_FILE_NAME).delete()
        File(runtimeDir, "Xvfb_screen0").delete()
        File(devShmDir, "Xvfb_screen0").delete()
        File(devShmDir, ".entropic_sysv_v2").delete()
        File(devShmDir, ".entropic_sysv_v3").delete()
        devShmDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("entropic_seg_")) f.delete()
        }

        hostPrepared = true
        onLog("[DISPLAY] Direct HWC host ready (${socketFile.name}, zero-disk SCM_RIGHTS + MIT-SHM).")
        return true
    }

    fun stopServer(onLog: (String) -> Unit = {}) {
        hostPrepared = false
        runCatching { socketFile.delete() }
        runCatching { dmabufSocketFile.delete() }
        runCatching { stateHeaderFile.delete() }
        onLog("[DISPLAY] Direct HWC display host detached.")
    }

    companion object {
        const val RING_FILE_NAME = "entropic-fb.ring"
        const val SOCKET_FILE_NAME = "entropic-display.sock"
        const val DMABUF_SOCKET_FILE_NAME = "entropic-dmabuf.sock"
        const val STATE_HDR_FILE_NAME = "entropic-display.hdr"

        private const val INTERFACE_DESC = "com.entropic.linux.X11Bridge"
        private const val CODE_PING = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val CODE_SET_SURFACE = IBinder.FIRST_CALL_TRANSACTION + 2
        private const val CODE_GET_X_CONN = IBinder.FIRST_CALL_TRANSACTION + 3

        @Volatile
        private var hostPrepared: Boolean = false

        fun isHostPrepared(): Boolean = hostPrepared

        fun pingServerOverBinder(remote: IBinder): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(INTERFACE_DESC)
                remote.transact(CODE_PING, data, reply, 0)
                reply.readException()
                reply.readInt() == 1
            } catch (_: Throwable) {
                false
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
