package com.entropic.linux.runtime

import android.content.Context
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import com.entropic.linux.EntropicContracts
import org.json.JSONObject
import java.io.File

object AdaptiveInput {
    fun isMouseEvent(ev: MotionEvent?): Boolean {
        if (ev == null) return false
        if ((ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) return true
        if ((ev.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE) return true
        return ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
    }
}

/**
 * Adaptive menu trigger for Touch vs Bluetooth/USB Mouse:
 *  - Touch finger: long-press opens [onMenu].
 *  - Hardware mouse: right-click (BUTTON_SECONDARY / context-click) opens [onMenu] immediately,
 *    and holding left-click does NOT trigger Android's touch long-press menu.
 */
fun View.setAdaptiveMenuTrigger(onMenu: () -> Unit) {
    var lastPointerWasMouse = false
    var lastMenuAtMs = 0L
    fun fireMenuOnce() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastMenuAtMs < 260L) return
        lastMenuAtMs = now
        onMenu()
    }
    setOnHoverListener { _, ev ->
        if (AdaptiveInput.isMouseEvent(ev)) lastPointerWasMouse = true
        false
    }
    setOnTouchListener { _, ev ->
        val isMouse = AdaptiveInput.isMouseEvent(ev)
        lastPointerWasMouse = isMouse
        if (isMouse && (ev.buttonState and MotionEvent.BUTTON_SECONDARY) != 0) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
                fireMenuOnce()
            }
            return@setOnTouchListener true
        }
        false
    }
    setOnGenericMotionListener { _, ev ->
        if (AdaptiveInput.isMouseEvent(ev)) {
            lastPointerWasMouse = true
            if (ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS && ev.actionButton == MotionEvent.BUTTON_SECONDARY) {
                fireMenuOnce()
                return@setOnGenericMotionListener true
            }
            if (ev.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE && ev.actionButton == MotionEvent.BUTTON_SECONDARY) {
                return@setOnGenericMotionListener true
            }
        }
        false
    }
    setOnContextClickListener {
        lastPointerWasMouse = true
        fireMenuOnce()
        true
    }
    setOnLongClickListener {
        if (lastPointerWasMouse) {
            // Hardware mouse: suppress Android long-press menu; user right-clicks for menus.
            true
        } else {
            fireMenuOnce()
            true
        }
    }
}

enum class TouchControlMode(val wire: String, val label: String, val summary: String) {
    TRACKPAD(
        "trackpad",
        "Trackpad",
        "Drag glides cursor; 1-tap click, double-tap+drag selects, 2-tap right, 3-tap middle, 2-finger scroll"
    ),
    DIRECT_TOUCH(
        "direct_touch",
        "Direct Touch",
        "Tap & drag directly under finger; long-press or 2-tap right, 3-tap middle, 2-finger scroll"
    ),
    DIRECT_CURSOR(
        "direct_cursor",
        "Direct Cursor",
        "Drag hovers cursor directly under finger; 1-tap click, double-tap+drag selects, 2-tap right"
    ),
    ONE_HAND(
        "one_hand",
        "Single-Handed",
        "Cursor floats above thumb; 1-tap click, long-press opens thumb action pill (Drag/Right/Mid/KB)"
    );

    companion object {
        fun fromWire(v: String?): TouchControlMode =
            entries.firstOrNull { it.wire.equals(v, ignoreCase = true) } ?: TRACKPAD
    }
}

data class InteractionSettings(
    val touchMode: TouchControlMode = TouchControlMode.TRACKPAD,
    val trackpadSensitivity: Float = 1.65f,
    val scrollSensitivity: Float = 1.0f,
    val naturalScroll: Boolean = true,
    val fourFingerKeyboard: Boolean = true,
    val showModifierStrip: Boolean = true,
    val tapToClick: Boolean = true,
    val cameraLens: String = "front"
)

object InteractionStore {
    private const val FILE_NAME = "interaction.json"

    private fun file(context: Context): File =
        File(EntropicContracts.configDir(context), FILE_NAME)

    fun load(context: Context): InteractionSettings {
        val f = file(context)
        if (!f.isFile) return InteractionSettings()
        return runCatching {
            val j = JSONObject(f.readText())
            InteractionSettings(
                touchMode = TouchControlMode.fromWire(j.optString("touch_mode", "trackpad")),
                trackpadSensitivity = j.optDouble("trackpad_sensitivity", 1.65).toFloat().coerceIn(0.6f, 3.5f),
                scrollSensitivity = j.optDouble("scroll_sensitivity", 1.0).toFloat().coerceIn(0.4f, 2.5f),
                naturalScroll = j.optBoolean("natural_scroll", true),
                fourFingerKeyboard = j.optBoolean("four_finger_keyboard", true),
                showModifierStrip = j.optBoolean("show_modifier_strip", true),
                tapToClick = j.optBoolean("tap_to_click", true),
                cameraLens = j.optString("camera_lens", "front").ifBlank { "front" }
            )
        }.getOrDefault(InteractionSettings())
    }

    fun save(context: Context, settings: InteractionSettings) {
        val j = JSONObject().apply {
            put("touch_mode", settings.touchMode.wire)
            put("trackpad_sensitivity", settings.trackpadSensitivity.toDouble())
            put("scroll_sensitivity", settings.scrollSensitivity.toDouble())
            put("natural_scroll", settings.naturalScroll)
            put("four_finger_keyboard", settings.fourFingerKeyboard)
            put("show_modifier_strip", settings.showModifierStrip)
            put("tap_to_click", settings.tapToClick)
            put("camera_lens", settings.cameraLens)
        }
        runCatching { file(context).writeText(j.toString(2)) }
    }
}
