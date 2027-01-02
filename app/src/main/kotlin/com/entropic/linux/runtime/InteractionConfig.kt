package com.entropic.linux.runtime

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import com.entropic.linux.EntropicContracts
import org.json.JSONObject
import java.io.File
import com.entropic.linux.ui.datum.DatumTokens

enum class MouseMenuPolicy(val wire: String, val label: String) {
    AUTO("auto", "Auto (Mouse Right-Click / Touch Hold)"),
    FORCE_MOUSE("force_mouse", "Force Mouse (Right-Click Only)"),
    TOUCH_ONLY("touch_only", "Touch Hold Only");

    companion object {
        fun fromWire(v: String?): MouseMenuPolicy =
            entries.firstOrNull { it.wire.equals(v, ignoreCase = true) } ?: AUTO
    }
}

object AdaptiveInput {
    @Volatile
    var policy: MouseMenuPolicy = MouseMenuPolicy.AUTO

    fun hasConnectedHardwareMouse(): Boolean {
        return runCatching {
            val ids = InputDevice.getDeviceIds()
            for (id in ids) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (dev.isVirtual) continue
                val src = dev.sources
                if ((src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                    (src and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE ||
                    (src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD ||
                    (src and InputDevice.SOURCE_TRACKBALL) == InputDevice.SOURCE_TRACKBALL
                ) {
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    fun isMouseEvent(ev: MotionEvent?): Boolean {
        if (ev == null) return false
        if (policy == MouseMenuPolicy.TOUCH_ONLY) return false
        val src = ev.source
        if ((src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) return true
        if ((src and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE) return true
        if ((src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD) return true
        if ((src and InputDevice.SOURCE_TRACKBALL) == InputDevice.SOURCE_TRACKBALL) return true
        if (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return true
        if (ev.buttonState != 0 || ev.actionButton != 0) return true
        if (policy == MouseMenuPolicy.FORCE_MOUSE) return true
        return false
    }
}

/**
 * Adaptive menu trigger for Touch vs Bluetooth/USB Mouse with instant zero-animation hover highlight:
 *  - Touch finger: long-press opens [onMenu].
 *  - Hardware mouse: right-click (BUTTON_SECONDARY / context-click) opens [onMenu] immediately,
 *    holding left-click suppresses Android's touch long-press menu (even for HID mice that spoof
 *    TOOL_TYPE_FINGER when FORCE_MOUSE is active or a physical mouse buttonState is present), and
 *    hovering swaps any flat GradientDrawable 1dp border to #E05A2B without animation.
 */
fun View.setAdaptiveMenuTrigger(
    onMenu: () -> Unit,
    onHover: ((View, MotionEvent) -> Unit)? = null
) {
    var lastPointerWasMouse = false
    var lastMenuAtMs = 0L
    val strokePx = (resources.displayMetrics.density).toInt().coerceAtLeast(1)
    val restBorderColor = Color.parseColor(DatumTokens.HEX_RULE)
    val hoverBorderColor = Color.parseColor(DatumTokens.HEX_SIGNAL)

    fun fireMenuOnce() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastMenuAtMs < 260L) return
        lastMenuAtMs = now
        onMenu()
    }

    setOnHoverListener { v, ev ->
        if (AdaptiveInput.isMouseEvent(ev)) {
            lastPointerWasMouse = true
            val bg = v.background
            if (bg is GradientDrawable) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER -> bg.mutate().let {
                        if (it is GradientDrawable) it.setStroke(strokePx, hoverBorderColor)
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> bg.mutate().let {
                        if (it is GradientDrawable) it.setStroke(strokePx, restBorderColor)
                    }
                }
            }
        }
        // F17: optional hover decorator so callers can compose a background swap into this
        // listener instead of attaching a second setOnHoverListener that would clobber it.
        onHover?.invoke(v, ev)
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
        val suppressTouchLongPress = when (AdaptiveInput.policy) {
            MouseMenuPolicy.FORCE_MOUSE -> true
            MouseMenuPolicy.TOUCH_ONLY -> false
            MouseMenuPolicy.AUTO -> lastPointerWasMouse
        }
        if (suppressTouchLongPress) {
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
    val cameraLens: String = "front",
    val mouseMenuPolicy: MouseMenuPolicy = MouseMenuPolicy.AUTO
)

object InteractionStore {
    private const val FILE_NAME = "interaction.json"

    private fun file(context: Context): File =
        File(EntropicContracts.configDir(context), FILE_NAME)

    fun load(context: Context): InteractionSettings {
        val f = file(context)
        if (!f.isFile) {
            AdaptiveInput.policy = MouseMenuPolicy.AUTO
            return InteractionSettings()
        }
        val loaded = runCatching {
            val j = JSONObject(f.readText())
            InteractionSettings(
                touchMode = TouchControlMode.fromWire(j.optString("touch_mode", "trackpad")),
                trackpadSensitivity = j.optDouble("trackpad_sensitivity", 1.65).toFloat().coerceIn(0.6f, 3.5f),
                scrollSensitivity = j.optDouble("scroll_sensitivity", 1.0).toFloat().coerceIn(0.4f, 2.5f),
                naturalScroll = j.optBoolean("natural_scroll", true),
                fourFingerKeyboard = j.optBoolean("four_finger_keyboard", true),
                showModifierStrip = j.optBoolean("show_modifier_strip", true),
                tapToClick = j.optBoolean("tap_to_click", true),
                cameraLens = j.optString("camera_lens", "front").ifBlank { "front" },
                mouseMenuPolicy = MouseMenuPolicy.fromWire(j.optString("mouse_menu_policy", "auto"))
            )
        }.getOrDefault(InteractionSettings())
        AdaptiveInput.policy = loaded.mouseMenuPolicy
        return loaded
    }

    fun save(context: Context, settings: InteractionSettings) {
        AdaptiveInput.policy = settings.mouseMenuPolicy
        val j = JSONObject().apply {
            put("touch_mode", settings.touchMode.wire)
            put("trackpad_sensitivity", settings.trackpadSensitivity.toDouble())
            put("scroll_sensitivity", settings.scrollSensitivity.toDouble())
            put("natural_scroll", settings.naturalScroll)
            put("four_finger_keyboard", settings.fourFingerKeyboard)
            put("show_modifier_strip", settings.showModifierStrip)
            put("tap_to_click", settings.tapToClick)
            put("camera_lens", settings.cameraLens)
            put("mouse_menu_policy", settings.mouseMenuPolicy.wire)
        }
        EntropicContracts.writeTextAtomic(file(context), j.toString(2))
    }
}
