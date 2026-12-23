package com.entropic.linux.runtime

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.view.Choreographer
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Dedicated-thread EGL14/GLES30 presenter.
 * Implements 30->60 2x Frame Sampling (01, 01, 02, 02, 03, 03):
 * - Even VSync ticks: upload dirty bounding box straight from MappedByteBuffer into VRAM texture and swap.
 * - Odd VSync ticks: zero mmap reads and zero texture uploads; re-issue VRAM desktop quad + 60Hz cursor quad.
 */
class EntropicGlRenderer(
    private val bridge: EntropicDisplayBridge,
    private val onFirstFrame: (Int, Int) -> Unit,
    private val onStats: (Long, Int, Int) -> Unit
) {
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var choreographer: Choreographer? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program: Int = 0
    private var uRectLoc: Int = -1
    private var uTexLoc: Int = -1
    private var uModeLoc: Int = -1
    private var desktopTex: Int = 0
    private var cursorTex: Int = 0

    private var surfaceW: Int = 0
    private var surfaceH: Int = 0
    private var fbW: Int = 0
    private var fbH: Int = 0
    private var fbFormat: Int = EntropicDisplayBridge.FMT_BGRX8888

    private var lastSeq: Long = 0L
    private var lastCursorSeq: Int = -1
    private var cursorW: Int = 12
    private var cursorH: Int = 12
    private var cursorXHot: Int = 0
    private var cursorYHot: Int = 0
    private var firstFrameReported: Boolean = false
    private var vsyncTick: Long = 0L
    private var active: Boolean = false

    @Volatile var duplicateOddTicks: Boolean = true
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

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            renderTick(frameTimeNanos)
            choreographer?.postFrameCallback(this)
        }
    }

    fun attach(surface: Surface, width: Int, height: Int) {
        detach()
        val thread = HandlerThread("entropic-gl-presenter").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler
        handler.post {
            surfaceW = width.coerceAtLeast(1)
            surfaceH = height.coerceAtLeast(1)
            if (initEgl(surface) && initGl()) {
                active = true
                vsyncTick = 0L
                lastSeq = 0L
                lastCursorSeq = -1
                choreographer = Choreographer.getInstance()
                if (!paused) choreographer?.postFrameCallback(frameCallback)
            }
        }
    }

    fun isPaused(): Boolean = paused

    fun setPaused(shouldPause: Boolean) {
        if (paused == shouldPause) return
        paused = shouldPause
        val h = glHandler ?: return
        h.post {
            if (!active) return@post
            val c = choreographer ?: return@post
            c.removeFrameCallback(frameCallback)
            if (!shouldPause) {
                lastSeq = 0L
                vsyncTick = 0L
                c.postFrameCallback(frameCallback)
            }
        }
    }

    fun resize(width: Int, height: Int) {
        glHandler?.post {
            surfaceW = width.coerceAtLeast(1)
            surfaceH = height.coerceAtLeast(1)
            updateViewportMetrics()
        }
    }

    fun detach() {
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null
        if (handler != null && thread != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            active = false
            handler.post {
                choreographer?.removeFrameCallback(frameCallback)
                choreographer = null
                releaseGlAndEgl()
                latch.countDown()
                android.os.Looper.myLooper()?.quitSafely()
            }
            runCatching { latch.await(800L, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    fun mapViewToFramebuffer(vx: Float, vy: Float): Pair<Int, Int> {
        val nx = ((vx - viewLeft) / viewWidth.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val ny = ((vy - viewTop) / viewHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val fx = (nx * (lastFbWidth - 1).coerceAtLeast(1)).toInt()
        val fy = (ny * (lastFbHeight - 1).coerceAtLeast(1)).toInt()
        return fx to fy
    }

    private fun renderTick(frameTimeNanos: Long) {
        if (paused || eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return
        val isEvenTick = (vsyncTick and 1L) == 0L
        vsyncTick++

        var uploadedDesktop = false
        if (isEvenTick) {
            val snap = bridge.readSnapshot()
            if (snap != null && snap.frameSeq > 0L) {
                if (snap.width != fbW || snap.height != fbH) {
                    reallocateDesktopTexture(snap.width, snap.height)
                    lastSeq = 0L
                }
                fbFormat = snap.format
                if (snap.cursorSeq != lastCursorSeq) {
                    uploadCursorTexture(snap)
                    lastCursorSeq = snap.cursorSeq
                }
                if (!pointerActive) {
                    pointerX = snap.cursorX.toFloat()
                    pointerY = snap.cursorY.toFloat()
                }
                if (snap.frameSeq != lastSeq) {
                    val skippedFrames = snap.frameSeq - lastSeq
                    val fullUpload = lastSeq == 0L || skippedFrames > 1L || snap.dirtyW <= 0 || snap.dirtyH <= 0
                    if (uploadDesktopSlot(snap, fullUpload)) {
                        lastSeq = snap.frameSeq
                        uploadedDesktop = true
                        if (!firstFrameReported) {
                            firstFrameReported = true
                            onFirstFrame(fbW, fbH)
                        }
                        if ((lastSeq % 30L) == 0L || lastSeq == 1L) {
                            onStats(lastSeq, fbW, fbH)
                        }
                    }
                }
            }
        }

        // On odd ticks, either perform 2x Frame Sampling (re-issue VRAM quad + 60Hz cursor) or hold if toggled off
        if (!isEvenTick && !duplicateOddTicks && !pointerActive) {
            return
        }

        if (fbW <= 0 || fbH <= 0) {
            GLES30.glViewport(0, 0, surfaceW, surfaceH)
            GLES30.glClearColor(0.043f, 0.059f, 0.078f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            return
        }

        if (!uploadedDesktop && !duplicateOddTicks && !isEvenTick && !pointerActive) return

        GLES30.glViewport(0, 0, surfaceW, surfaceH)
        GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uTexLoc, 0)

        // Pass 1: Desktop quad (zero-copy VRAM texture on odd ticks)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, desktopTex)
        val mode = if (fbFormat == EntropicDisplayBridge.FMT_BGRX8888) 1 else 0
        GLES30.glUniform1i(uModeLoc, mode)
        val leftNdc = (viewLeft / surfaceW) * 2f - 1f
        val rightNdc = ((viewLeft + viewWidth) / surfaceW) * 2f - 1f
        val topNdc = 1f - (viewTop / surfaceH) * 2f
        val bottomNdc = 1f - ((viewTop + viewHeight) / surfaceH) * 2f
        GLES30.glUniform4f(uRectLoc, leftNdc, bottomNdc, rightNdc, topNdc)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Pass 2: 60Hz hardware-composited cursor quad
        if (cursorW > 0 && cursorH > 0) {
            val sx = viewWidth / fbW.toFloat()
            val sy = viewHeight / fbH.toFloat()
            val cxPx = viewLeft + (pointerX - cursorXHot) * sx
            val cyPx = viewTop + (pointerY - cursorYHot) * sy
            val cwPx = cursorW * sx
            val chPx = cursorH * sy
            val cLeft = (cxPx / surfaceW) * 2f - 1f
            val cRight = ((cxPx + cwPx) / surfaceW) * 2f - 1f
            val cTop = 1f - (cyPx / surfaceH) * 2f
            val cBottom = 1f - ((cyPx + chPx) / surfaceH) * 2f
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cursorTex)
            GLES30.glUniform1i(uModeLoc, 2)
            GLES30.glUniform4f(uRectLoc, cLeft, cBottom, cRight, cTop)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisable(GLES30.GL_BLEND)
        }

        runCatching { EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, frameTimeNanos) }
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun reallocateDesktopTexture(w: Int, h: Int) {
        fbW = w
        fbH = h
        lastFbWidth = w
        lastFbHeight = h
        updateViewportMetrics()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, desktopTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, 0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
    }

    private fun uploadDesktopSlot(snap: RingFrameSnapshot, fullUpload: Boolean): Boolean {
        val buf = bridge.duplicateSlotView(snap.activeSlot, snap.slotBytes) ?: return false
        val dx = if (fullUpload) 0 else snap.dirtyX.coerceIn(0, snap.width - 1)
        val dy = if (fullUpload) 0 else snap.dirtyY.coerceIn(0, snap.height - 1)
        val dw = if (fullUpload) snap.width else snap.dirtyW.coerceIn(1, snap.width - dx)
        val dh = if (fullUpload) snap.height else snap.dirtyH.coerceIn(1, snap.height - dy)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, desktopTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, snap.width)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, dx)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, dy)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, dx, dy, dw, dh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, 0)
        return true
    }

    private fun uploadCursorTexture(snap: RingFrameSnapshot) {
        val cBuf = bridge.duplicateCursorView(snap.cursorW, snap.cursorH)
        if (cBuf != null && snap.cursorVisible) {
            cursorW = snap.cursorW
            cursorH = snap.cursorH
            cursorXHot = snap.cursorXHot
            cursorYHot = snap.cursorYHot
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cursorTex)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, 0)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, 0)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, cursorW, cursorH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, cBuf)
        } else {
            uploadFallbackCursor()
        }
    }

    private fun uploadFallbackCursor() {
        cursorW = 12
        cursorH = 12
        cursorXHot = 0
        cursorYHot = 0
        val pixels = ByteBuffer.allocateDirect(12 * 12 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until 12) {
            for (x in 0 until 12) {
                val inside = x <= y && y < 10 && x < 8
                val border = inside && (x == 0 || x == y || y == 9)
                if (border) {
                    pixels.put(0).put(0).put(0).put(255.toByte())
                } else if (inside) {
                    pixels.put(255.toByte()).put(255.toByte()).put(255.toByte()).put(255.toByte())
                } else {
                    pixels.put(0).put(0).put(0).put(0)
                }
            }
        }
        pixels.flip()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cursorTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 12, 12, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
    }

    private fun updateViewportMetrics() {
        if (surfaceW <= 0 || surfaceH <= 0 || fbW <= 0 || fbH <= 0) return
        val surfAspect = surfaceW.toFloat() / surfaceH.toFloat()
        val fbAspect = fbW.toFloat() / fbH.toFloat()
        if (surfAspect > fbAspect) {
            viewHeight = surfaceH.toFloat()
            viewWidth = viewHeight * fbAspect
            viewLeft = (surfaceW - viewWidth) * 0.5f
            viewTop = 0f
        } else {
            viewWidth = surfaceW.toFloat()
            viewHeight = viewWidth / fbAspect
            viewLeft = 0f
            viewTop = (surfaceH - viewHeight) * 0.5f
        }
    }

    private fun initEgl(surface: Surface): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfig = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfig, 0) || numConfig[0] <= 0) {
            return false
        }
        val cfg = configs[0] ?: return false
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false
        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, surfAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false
        EGL14.eglSwapInterval(eglDisplay, 1)
        return true
    }

    private fun initGl(): Boolean {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vs == 0 || fs == 0) return false
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) return false

        uRectLoc = GLES30.glGetUniformLocation(program, "uRect")
        uTexLoc = GLES30.glGetUniformLocation(program, "uTex")
        uModeLoc = GLES30.glGetUniformLocation(program, "uMode")

        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        desktopTex = texIds[0]
        cursorTex = texIds[1]
        for (id in texIds) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        uploadFallbackCursor()
        return true
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun releaseGlAndEgl() {
        if (desktopTex != 0 || cursorTex != 0) {
            GLES30.glDeleteTextures(2, intArrayOf(desktopTex, cursorTex), 0)
            desktopTex = 0
            cursorTex = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    companion object {
        private const val VERTEX_SHADER = """
            #version 300 es
            uniform vec4 uRect;
            out vec2 vUv;
            void main() {
                int id = gl_VertexID;
                float u = (id == 1 || id == 3) ? 1.0 : 0.0;
                float v = (id == 2 || id == 3) ? 1.0 : 0.0;
                vUv = vec2(u, v);
                float x = mix(uRect.x, uRect.z, u);
                float y = mix(uRect.w, uRect.y, v);
                gl_Position = vec4(x, y, 0.0, 1.0);
            }
        """

        private const val FRAGMENT_SHADER = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            uniform int uMode;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                vec4 c = texture(uTex, vUv);
                if (uMode == 1) {
                    fragColor = vec4(c.b, c.g, c.r, 1.0);
                } else if (uMode == 0) {
                    fragColor = vec4(c.r, c.g, c.b, 1.0);
                } else {
                    fragColor = c;
                }
            }
        """
    }
}
