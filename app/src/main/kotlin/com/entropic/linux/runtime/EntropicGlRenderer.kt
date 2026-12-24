package com.entropic.linux.runtime

import android.os.Handler
import android.os.Looper
import android.view.Surface

/**
 * Zero-EGL / Zero-GLES HWC Display Controller.
 * Dissolves the legacy EGL14/GLES30 Choreographer 30->60 render loop completely:
 * Android's Hardware Composer (ASurfaceControl + triple-buffered AHardwareBuffer +
 * Host Vulkan DMA-BUF / ARM64 NEON multi-tile scanout + DPU cursor plane) runs inside
 * libentropic_hwc.so at 0% idle CPU/GPU and native panel VSync (60/90/120/144 Hz).
 */
class EntropicGlRenderer(
    private val bridge: EntropicDisplayBridge,
    private val onFirstFrame: (Int, Int) -> Unit,
    private val onStats: (Long, Int, Int) -> Unit
) {
    private val uiHandler = Handler(Looper.getMainLooper())
    private var attached: Boolean = false
    private var firstFrameReported: Boolean = false
    private var lastObservedSeq: Long = 0L

    @Volatile private var paused: Boolean = false
    @Volatile var pointerX: Float = 640f
    @Volatile var pointerY: Float = 360f
    @Volatile var pointerActive: Boolean = false
    @Volatile var lastFbWidth: Int = 1280
    @Volatile var lastFbHeight: Int = 720
    @Volatile var viewLeft: Float = 0f
    @Volatile var viewTop: Float = 0f
    @Volatile var viewWidth: Float = 1f
    @Volatile var viewHeight: Float = 1f
    @Volatile var refreshHz: Int = 60
        private set
    @Volatile var activeHwcMode: Int = EntropicHwcNative.HWC_MODE_DETACHED
    @Volatile var activeTransportBadge: String = "HWC-INIT"

    private val statsPoll = object : Runnable {
        override fun run() {
            if (!attached) return
            syncFromNative()
            uiHandler.postDelayed(this, if (firstFrameReported) 500L else 100L)
        }
    }

    fun attach(
        surface: Surface,
        width: Int,
        height: Int,
        surfaceControl: Any? = null,
        panelRefreshHz: Int = refreshHz
    ) {
        refreshHz = panelRefreshHz.coerceIn(30, 240)
        bridge.start(refreshHz)
        activeHwcMode = bridge.attachSurface(surface, surfaceControl, width, height, refreshHz)
        attached = true
        firstFrameReported = false
        lastObservedSeq = 0L
        bridge.setPaused(paused)
        syncFromNative()
        uiHandler.removeCallbacks(statsPoll)
        uiHandler.postDelayed(statsPoll, 80L)
    }

    fun isPaused(): Boolean = paused

    fun setPaused(shouldPause: Boolean) {
        if (paused == shouldPause) return
        paused = shouldPause
        bridge.setPaused(shouldPause)
    }

    fun resetFrameGate() {
        firstFrameReported = false
        lastObservedSeq = 0L
        if (attached) {
            uiHandler.removeCallbacks(statsPoll)
            uiHandler.postDelayed(statsPoll, 60L)
        }
    }

    fun resize(width: Int, height: Int, panelRefreshHz: Int = refreshHz) {
        refreshHz = panelRefreshHz.coerceIn(30, 240)
        bridge.resizeSurface(width, height, refreshHz)
        syncFromNative()
    }

    fun setRefreshHz(panelRefreshHz: Int) {
        val clamped = panelRefreshHz.coerceIn(30, 240)
        if (clamped == refreshHz) return
        refreshHz = clamped
        bridge.setHostRefreshHz(clamped)
    }

    fun moveCursor(fx: Int, fy: Int) {
        pointerX = fx.toFloat()
        pointerY = fy.toFloat()
        pointerActive = true
        bridge.moveCursor(fx, fy)
    }

    fun detach() {
        attached = false
        uiHandler.removeCallbacks(statsPoll)
        bridge.detachSurface()
        activeHwcMode = EntropicHwcNative.HWC_MODE_DETACHED
    }

    fun syncFromNative(): HwcStats {
        val st = bridge.readStats()
        lastFbWidth = st.fbWidth
        lastFbHeight = st.fbHeight
        viewLeft = st.viewLeft
        viewTop = st.viewTop
        viewWidth = st.viewWidth
        viewHeight = st.viewHeight
        refreshHz = st.refreshHz
        activeHwcMode = st.hwcMode
        activeTransportBadge = st.transportBadge()

        if (st.frameSeq > 0L) {
            if (!firstFrameReported) {
                firstFrameReported = true
                onFirstFrame(st.fbWidth, st.fbHeight)
            }
            if (st.frameSeq != lastObservedSeq) {
                lastObservedSeq = st.frameSeq
                onStats(st.frameSeq, st.fbWidth, st.fbHeight)
            }
        }
        return st
    }

    fun mapViewToFramebuffer(vx: Float, vy: Float): Pair<Int, Int> {
        val nx = ((vx - viewLeft) / viewWidth.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val ny = ((vy - viewTop) / viewHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val fx = (nx * (lastFbWidth - 1).coerceAtLeast(1)).toInt()
        val fy = (ny * (lastFbHeight - 1).coerceAtLeast(1)).toInt()
        return fx to fy
    }
}
