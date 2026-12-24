package com.entropic.linux.runtime

import android.view.Surface

/**
 * JNI bridge into libentropic_wl.so — self-contained zero-dependency C11 Native Wayland
 * compositor running inside Android's :display process (outside PRoot) with direct
 * AHardwareBuffer + ASurfaceControl HWC scanout, wl_shm NEON blit, and Host Vulkan
 * DMA-BUF capability probing.
 */
object EntropicWlNative {

    const val VK_CAP_VULKAN = 1
    const val VK_CAP_DMABUF_AHB = 2
    const val VK_CAP_DRM_MODIFIER = 4

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadError: String? = null

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            return runCatching {
                System.loadLibrary("entropic_wl")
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

    @JvmStatic external fun nativeProbeCapabilities(): Int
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
    @JvmStatic external fun nativeSetVramBudget(handle: Long, vramMb: Int)
}
