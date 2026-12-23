package com.entropic.linux.runtime

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.Os
import android.view.Surface
import com.entropic.linux.EntropicContracts
import java.io.File

/**
 * Baremetal display host coordinator.
 * Linux owns headless X11 + entropic-presentd; Android maps the shared-memory ring directly.
 */
class XlorieBridge(private val context: Context) {

    val ringFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), RING_FILE_NAME)

    val socketFile: File
        get() = File(EntropicContracts.entropicRuntimeDir(context), SOCKET_FILE_NAME)

    fun isNativeLibraryPresent(): Boolean = true
    fun isJniWrapperPresent(): Boolean = true

    val binder: IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < CODE_PING || code > CODE_GET_X_CONN) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(INTERFACE_DESC)
            reply?.writeNoException()
            if (code == CODE_PING) reply?.writeInt(if (hostPrepared) 1 else 0)
            if (code == CODE_GET_X_CONN) reply?.writeInt(0)
            return true
        }
    }

    fun startXServerIfAvailable(onLog: (String) -> Unit, distroRootfs: File? = null): Boolean {
        val sharedTmp = EntropicContracts.sharedTmpDir(context).apply { mkdirs() }
        val x11Unix = File(sharedTmp, ".X11-unix").apply { mkdirs() }
        val runtimeDir = EntropicContracts.entropicRuntimeDir(context).apply { mkdirs() }
        runCatching { Os.chmod(sharedTmp.absolutePath, 0x3FF) }
        runCatching { Os.chmod(x11Unix.absolutePath, 0x3FF) }
        runCatching { Os.chmod(runtimeDir.absolutePath, 0x3FF) }
        File(sharedTmp, ".X0-lock").delete()
        File(x11Unix, "X0").delete()
        socketFile.delete()
        ringFile.delete()
        File(runtimeDir, "Xvfb_screen0").delete()
        hostPrepared = true
        onLog("[DISPLAY] Baremetal shared-memory host ready (${ringFile.name}, ${socketFile.name}).")
        return true
    }

    fun attachSurfaceIfSupported(surface: Surface?, width: Int, height: Int, dpi: Int) {}

    fun stopServer(onLog: (String) -> Unit = {}) {
        hostPrepared = false
        runCatching { socketFile.delete() }
        onLog("[DISPLAY] Baremetal display host detached.")
    }

    companion object {
        const val RING_FILE_NAME = "entropic-fb.ring"
        const val SOCKET_FILE_NAME = "entropic-display.sock"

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

        fun sendSurfaceOverBinder(remote: IBinder, surface: Surface?, name: String = "screen"): Boolean = false
        fun requestXConnectionOverBinder(remote: IBinder): ParcelFileDescriptor? = null
    }
}
