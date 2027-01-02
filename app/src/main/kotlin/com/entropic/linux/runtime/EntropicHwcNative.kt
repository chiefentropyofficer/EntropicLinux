package com.entropic.linux.runtime

import android.view.Surface

/**
 * JNI bridge into libentropic_hwc.so (native ASurfaceControl + triple-buffered AHardwareBuffer +
 * Host Vulkan DMA-BUF + ARM64 NEON multi-tile direct scanout + DPU hardware cursor plane).
 */
object EntropicHwcNative {

    const val HWC_MODE_DETACHED = 0
    const val HWC_MODE_ASURFACE = 1
    const val HWC_MODE_VK_DMABUF = 2
    const val HWC_MODE_ANW_DIRECT = 3

    const val MODE_SHM_DIRECT = 1
    const val MODE_DMABUF_GPU = 2

    const val IN_MOUSE_MOVE = 1
    const val IN_MOUSE_BUTTON = 2
    const val IN_KEY_EVENT = 3
    const val IN_FULL_REFRESH = 4
    const val IN_HIDE_CURSOR = 5
    const val IN_SET_REFRESH_HZ = 6
    const val IN_FRAME_ACK = 7
    const val IN_CLIPBOARD_SYNC = 8
    const val IN_TYPE_TEXT = 9 // R14 (audit F-11/KB-3): guest presentd reads typetext.in and types it via XKB direct-Unicode keysyms

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadError: String? = null

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            return runCatching {
                System.loadLibrary("entropic_hwc")
                loaded = true
                loadError = null
                true
            }.getOrElse { err ->
                loadError = err.message ?: err.javaClass.simpleName
                false
            }
        }
    }

    fun lastLoadError(): String? = loadError

    @JvmStatic external fun nativeCreate(sockPath: String, initialHz: Int): Long
    @JvmStatic external fun nativeDestroy(handle: Long)
    @JvmStatic external fun nativeSwitchSocket(handle: Long, newSockPath: String)
    @JvmStatic external fun nativeAttachSurface(
        handle: Long,
        surface: Surface,
        surfaceControl: Any?,
        width: Int,
        height: Int,
        refreshHz: Int
    ): Int
    @JvmStatic external fun nativeResizeSurface(handle: Long, width: Int, height: Int, refreshHz: Int)
    @JvmStatic external fun nativeDetachSurface(handle: Long)
    @JvmStatic external fun nativeSetPaused(handle: Long, paused: Boolean)
    @JvmStatic external fun nativeMoveCursor(handle: Long, fx: Int, fy: Int)
    @JvmStatic external fun nativeSendInput(handle: Long, type: Int, a: Int, b: Int)
    @JvmStatic external fun nativePackStats(handle: Long, outStats: LongArray)
    @JvmStatic external fun nativeBalloonPidsToZram(pids: IntArray): Int
}
