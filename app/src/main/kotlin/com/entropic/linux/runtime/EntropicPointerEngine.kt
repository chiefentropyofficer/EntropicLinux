package com.entropic.linux.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot

class EntropicPointerEngine(
    context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun mapViewToFb(vx: Float, vy: Float): Pair<Int, Int>
        fun getViewSize(): Pair<Float, Float>
        fun getFbSize(): Pair<Int, Int>
        fun getCursorPos(): Pair<Float, Float>
        fun onCursorMove(fx: Int, fy: Int)
        fun onMouseButton(button: Int, down: Boolean)
        fun onFourFingerBonk()
        fun onThreeFingerSwipeUp() = Unit
        fun onOneHandActionMenu(viewX: Float, viewY: Float)
    }

    var settings: InteractionSettings = InteractionSettings()
    @Volatile var dragLockActive: Boolean = false

    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(10f * density)
    private val scrollStepPx = 22f * density
    private val threeFingerSwipePx = 42f * density
    private val oneHandOffsetPx = 44f * density
    private val handler = Handler(Looper.getMainLooper())

    private var mouseButtonMask = 0
    private var gestureDownTimeMs = 0L
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var maxPointers = 0
    private var moved = false
    private var scrolling = false
    private var swallowGesture = false
    private var leftHeld = false
    private var doubleTapDragArmed = false

    private var lastSingleTapUpMs = 0L
    private var lastSingleTapX = 0f
    private var lastSingleTapY = 0f

    private var twoFingerLastX = 0f
    private var twoFingerLastY = 0f
    private var threeFingerStartX = 0f
    private var threeFingerStartY = 0f
    private var threeFingerTracked = false
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f

    private var longPressRunnable: Runnable? = null

    fun toggleDragLock(): Boolean {
        dragLockActive = !dragLockActive
        callbacks.onMouseButton(1, dragLockActive)
        return dragLockActive
    }

    fun releaseAllButtons() {
        cancelLongPress()
        if (leftHeld || dragLockActive) {
            leftHeld = false
            dragLockActive = false
            callbacks.onMouseButton(1, false)
        }
    }

    fun handleTouchEvent(ev: MotionEvent): Boolean {
        val isMouse = (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
        if (isMouse) {
            // Hardware mouse: never allow Android touch long-press menu emulation; right-click is native Button 3.
            cancelLongPress()
            val (fx, fy) = callbacks.mapViewToFb(ev.x, ev.y)
            callbacks.onCursorMove(fx, fy)
            syncHardwareMouseButtons(ev.buttonState)
            return true
        }

        val action = ev.actionMasked
        if (ev.pointerCount > maxPointers) maxPointers = ev.pointerCount

        // 4-finger simultaneous bonk: toggle keyboard immediately and swallow the entire gesture
        if (action == MotionEvent.ACTION_POINTER_DOWN && ev.pointerCount >= 4 && settings.fourFingerKeyboard) {
            cancelLongPress()
            if (leftHeld) {
                leftHeld = false
                callbacks.onMouseButton(1, false)
            }
            if (!swallowGesture) {
                swallowGesture = true
                callbacks.onFourFingerBonk()
            }
            return true
        }

        if (swallowGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                resetGestureState()
            }
            return true
        }

        when (action) {
            MotionEvent.ACTION_DOWN -> onPrimaryDown(ev)
            MotionEvent.ACTION_POINTER_DOWN -> onSecondaryDown(ev)
            MotionEvent.ACTION_MOVE -> onMove(ev)
            MotionEvent.ACTION_POINTER_UP -> onSecondaryUp(ev)
            MotionEvent.ACTION_UP -> onPrimaryUp(ev)
            MotionEvent.ACTION_CANCEL -> onCancel()
        }
        return true
    }

    fun handleGenericMotion(ev: MotionEvent): Boolean {
        val (fx, fy) = callbacks.mapViewToFb(ev.x, ev.y)
        callbacks.onCursorMove(fx, fy)
        when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> return true
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                // Consume hardware mouse button presses/releases here (idempotent via buttonState XOR)
                // so Android/One UI NEVER converts an unconsumed BUTTON_SECONDARY right-click into System Back.
                cancelLongPress()
                syncHardwareMouseButtons(ev.buttonState)
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v > 0f) pulseButton(4) else if (v < 0f) pulseButton(5)
                val h = ev.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (h < 0f) pulseButton(6) else if (h > 0f) pulseButton(7)
                return true
            }
        }
        return false
    }

    private fun onPrimaryDown(ev: MotionEvent) {
        cancelLongPress()
        gestureDownTimeMs = SystemClock.uptimeMillis()
        downX = ev.x
        downY = ev.y
        lastX = ev.x
        lastY = ev.y
        maxPointers = 1
        moved = false
        scrolling = false
        swallowGesture = false
        scrollAccumX = 0f
        scrollAccumY = 0f

        val dt = gestureDownTimeMs - lastSingleTapUpMs
        val dist = hypot(ev.x - lastSingleTapX, ev.y - lastSingleTapY)
        doubleTapDragArmed = dt in 1L..290L && dist < touchSlop * 2.5f

        when (settings.touchMode) {
            TouchControlMode.TRACKPAD -> Unit
            TouchControlMode.DIRECT_TOUCH -> {
                val (fx, fy) = callbacks.mapViewToFb(ev.x, ev.y)
                callbacks.onCursorMove(fx, fy)
                scheduleLongPress(420L) {
                    if (!moved && maxPointers == 1 && !swallowGesture) {
                        swallowGesture = true
                        pulseButton(3)
                    }
                }
            }
            TouchControlMode.DIRECT_CURSOR -> {
                val (fx, fy) = callbacks.mapViewToFb(ev.x, ev.y)
                callbacks.onCursorMove(fx, fy)
            }
            TouchControlMode.ONE_HAND -> {
                val (fx, fy) = mapOneHandFb(ev.x, ev.y)
                callbacks.onCursorMove(fx, fy)
                scheduleLongPress(380L) {
                    if (!moved && maxPointers == 1 && !swallowGesture) {
                        swallowGesture = true
                        callbacks.onOneHandActionMenu(ev.x, ev.y)
                    }
                }
            }
        }
    }

    private fun onSecondaryDown(ev: MotionEvent) {
        cancelLongPress()
        if (leftHeld && !dragLockActive) {
            leftHeld = false
            callbacks.onMouseButton(1, false)
        }
        if (ev.pointerCount == 2) {
            twoFingerLastX = (ev.getX(0) + ev.getX(1)) * 0.5f
            twoFingerLastY = (ev.getY(0) + ev.getY(1)) * 0.5f
            scrollAccumX = 0f
            scrollAccumY = 0f
        } else if (ev.pointerCount == 3) {
            threeFingerStartX = (ev.getX(0) + ev.getX(1) + ev.getX(2)) / 3f
            threeFingerStartY = (ev.getY(0) + ev.getY(1) + ev.getY(2)) / 3f
            threeFingerTracked = true
        }
    }

    private fun onMove(ev: MotionEvent) {
        if (ev.pointerCount == 3) {
            val cx = (ev.getX(0) + ev.getX(1) + ev.getX(2)) / 3f
            val cy = (ev.getY(0) + ev.getY(1) + ev.getY(2)) / 3f
            if (!threeFingerTracked) {
                threeFingerStartX = cx
                threeFingerStartY = cy
                threeFingerTracked = true
                return
            }
            val dx = cx - threeFingerStartX
            val dy = cy - threeFingerStartY
            if (hypot(dx, dy) > touchSlop) {
                moved = true
                cancelLongPress()
            }
            if (dy <= -threeFingerSwipePx && abs(dy) > abs(dx) * 1.35f) {
                swallowGesture = true
                threeFingerTracked = false
                callbacks.onThreeFingerSwipeUp()
            }
            return
        }

        if (ev.pointerCount == 2) {
            val cx = (ev.getX(0) + ev.getX(1)) * 0.5f
            val cy = (ev.getY(0) + ev.getY(1)) * 0.5f
            val dx = cx - twoFingerLastX
            val dy = cy - twoFingerLastY
            twoFingerLastX = cx
            twoFingerLastY = cy

            scrollAccumX += dx * settings.scrollSensitivity
            scrollAccumY += dy * settings.scrollSensitivity
            if (abs(scrollAccumY) >= scrollStepPx || abs(scrollAccumX) >= scrollStepPx) {
                scrolling = true
                moved = true
                cancelLongPress()
            }
            while (scrollAccumY >= scrollStepPx) {
                scrollAccumY -= scrollStepPx
                pulseButton(if (settings.naturalScroll) 4 else 5)
            }
            while (scrollAccumY <= -scrollStepPx) {
                scrollAccumY += scrollStepPx
                pulseButton(if (settings.naturalScroll) 5 else 4)
            }
            while (scrollAccumX >= scrollStepPx) {
                scrollAccumX -= scrollStepPx
                pulseButton(if (settings.naturalScroll) 6 else 7)
            }
            while (scrollAccumX <= -scrollStepPx) {
                scrollAccumX += scrollStepPx
                pulseButton(if (settings.naturalScroll) 7 else 6)
            }
            return
        }

        if (ev.pointerCount != 1 || maxPointers > 1) return

        val totalDist = hypot(ev.x - downX, ev.y - downY)
        if (!moved && totalDist > touchSlop) {
            moved = true
            cancelLongPress()
            if (settings.touchMode == TouchControlMode.DIRECT_TOUCH && !leftHeld) {
                leftHeld = true
                callbacks.onMouseButton(1, true)
            } else if ((settings.touchMode == TouchControlMode.TRACKPAD || settings.touchMode == TouchControlMode.DIRECT_CURSOR) && doubleTapDragArmed && !leftHeld) {
                leftHeld = true
                callbacks.onMouseButton(1, true)
            }
        }

        val dx = ev.x - lastX
        val dy = ev.y - lastY
        lastX = ev.x
        lastY = ev.y

        when (settings.touchMode) {
            TouchControlMode.TRACKPAD -> {
                if (moved) {
                    val (vw, vh) = callbacks.getViewSize()
                    val (fbW, fbH) = callbacks.getFbSize()
                    val (curX, curY) = callbacks.getCursorPos()
                    val speed = hypot(dx, dy) / density
                    val accel = (1.0f + (speed / 28f).coerceAtMost(1.3f)) * settings.trackpadSensitivity
                    val scaleX = fbW.toFloat() / vw.coerceAtLeast(1f)
                    val scaleY = fbH.toFloat() / vh.coerceAtLeast(1f)
                    val nx = (curX + dx * scaleX * accel).coerceIn(0f, (fbW - 1).coerceAtLeast(1).toFloat())
                    val ny = (curY + dy * scaleY * accel).coerceIn(0f, (fbH - 1).coerceAtLeast(1).toFloat())
                    callbacks.onCursorMove(nx.toInt(), ny.toInt())
                }
            }
            TouchControlMode.DIRECT_TOUCH, TouchControlMode.DIRECT_CURSOR -> {
                val (fx, fy) = callbacks.mapViewToFb(ev.x, ev.y)
                callbacks.onCursorMove(fx, fy)
            }
            TouchControlMode.ONE_HAND -> {
                val (fx, fy) = mapOneHandFb(ev.x, ev.y)
                callbacks.onCursorMove(fx, fy)
            }
        }
    }

    private fun onSecondaryUp(ev: MotionEvent) {
        if (ev.pointerCount == 2) {
            val remIdx = if (ev.actionIndex == 0) 1 else 0
            lastX = ev.getX(remIdx)
            lastY = ev.getY(remIdx)
        }
        if (ev.pointerCount == 3) {
            // R8-2: 3→2 transition — one finger of a three-finger gesture lifted (the
            // lifting pointer is still counted in THIS event). The two-finger scroll
            // midpoint was captured when the SECOND finger went down, so the next
            // 2-finger MOVE would diff against that stale pre-gesture midpoint and fire
            // a phantom scroll burst (roughly half the finger spacing, direction
            // depending on which fingers remained). Re-baseline from the two REMAINING
            // pointers, reset the accumulators, and end three-finger tracking — the same
            // reset the ==2 arm of onSecondaryDown performs for a fresh two-finger gesture.
            val lift = ev.actionIndex
            val r1 = if (lift == 0) 1 else 0
            val r2 = if (lift == 2) 1 else 2
            twoFingerLastX = (ev.getX(r1) + ev.getX(r2)) * 0.5f
            twoFingerLastY = (ev.getY(r1) + ev.getY(r2)) * 0.5f
            scrollAccumX = 0f
            scrollAccumY = 0f
            threeFingerTracked = false
        }
    }

    private fun onPrimaryUp(ev: MotionEvent) {
        cancelLongPress()
        val now = SystemClock.uptimeMillis()
        val duration = now - gestureDownTimeMs

        if (leftHeld) {
            leftHeld = false
            callbacks.onMouseButton(1, false)
            resetGestureState()
            return
        }

        if (dragLockActive && !moved && maxPointers == 1) {
            dragLockActive = false
            callbacks.onMouseButton(1, false)
            resetGestureState()
            return
        }

        if (!scrolling && duration < 330L) {
            when {
                maxPointers == 3 && !moved -> pulseButton(2)
                maxPointers == 2 -> pulseButton(3)
                maxPointers == 1 && !moved && settings.tapToClick -> {
                    if (settings.touchMode == TouchControlMode.DIRECT_TOUCH || settings.touchMode == TouchControlMode.DIRECT_CURSOR) {
                        val (fx, fy) = callbacks.mapViewToFb(ev.x, ev.y)
                        callbacks.onCursorMove(fx, fy)
                    } else if (settings.touchMode == TouchControlMode.ONE_HAND) {
                        val (fx, fy) = mapOneHandFb(ev.x, ev.y)
                        callbacks.onCursorMove(fx, fy)
                    }
                    pulseButton(1)
                    lastSingleTapUpMs = now
                    lastSingleTapX = ev.x
                    lastSingleTapY = ev.y
                }
            }
        }
        resetGestureState()
    }

    private fun onCancel() {
        cancelLongPress()
        if (leftHeld && !dragLockActive) {
            leftHeld = false
            callbacks.onMouseButton(1, false)
        }
        resetGestureState()
    }

    private fun resetGestureState() {
        maxPointers = 0
        moved = false
        scrolling = false
        swallowGesture = false
        doubleTapDragArmed = false
        threeFingerTracked = false
        scrollAccumX = 0f
        scrollAccumY = 0f
    }

    private fun mapOneHandFb(vx: Float, vy: Float): Pair<Int, Int> =
        callbacks.mapViewToFb(vx, (vy - oneHandOffsetPx).coerceAtLeast(0f))

    private fun pulseButton(btn: Int) {
        callbacks.onMouseButton(btn, true)
        callbacks.onMouseButton(btn, false)
    }

    private fun syncHardwareMouseButtons(newMask: Int) {
        val diff = newMask xor mouseButtonMask
        if (diff == 0) return
        if ((diff and MotionEvent.BUTTON_PRIMARY) != 0) {
            callbacks.onMouseButton(1, (newMask and MotionEvent.BUTTON_PRIMARY) != 0)
        }
        if ((diff and MotionEvent.BUTTON_TERTIARY) != 0) {
            callbacks.onMouseButton(2, (newMask and MotionEvent.BUTTON_TERTIARY) != 0)
        }
        if ((diff and MotionEvent.BUTTON_SECONDARY) != 0) {
            callbacks.onMouseButton(3, (newMask and MotionEvent.BUTTON_SECONDARY) != 0)
        }
        mouseButtonMask = newMask
    }

    private fun scheduleLongPress(delayMs: Long, block: () -> Unit) {
        cancelLongPress()
        val r = Runnable { block() }
        longPressRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun cancelLongPress() {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
    }
}
