package com.entropic.linux.runtime

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * Invisible 1x1 IME sink that ONLY becomes a text editor when explicitly armed
 * (e.g., 4-finger bonk). Translates Samsung Keyboard / Gboard commitText() and
 * deleteSurroundingText() directly into X11 evdev keystrokes.
 */
class EntropicImeSinkView(
    context: Context,
    private val onCommitString: (String) -> Unit,
    private val onBackspaceCount: (Int) -> Unit,
    private val onImeKeyEvent: (KeyEvent) -> Boolean
) : View(context) {

    @Volatile var imeArmed: Boolean = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = imeArmed

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!imeArmed) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            // Composing-region state: a composing IME re-sends the WHOLE growing region on
            // every update ("h","he","hel",...). Forwarding those as commits duplicated the
            // text ("hhehelhellhello"). Track the composing prefix and only emit the DELTA,
            // deleting backwards when the region shrinks or is replaced, and emitting the
            // final text once on commitText — the guest sees exactly the typed characters.
            private var composing: String = ""

            private fun clearComposingViaBackspaces(keepCount: Int) {
                if (composing.length > keepCount) {
                    val backspaces = composing.length - keepCount
                    if (backspaces > 0) onBackspaceCount(backspaces)
                }
                composing = if (keepCount > 0) composing.take(keepCount) else ""
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                // A commit finalizes any pending composition first (IMEs call this without
                // a preceding finishComposingText when picking a suggestion/emoji).
                if (composing.isNotEmpty()) clearComposingViaBackspaces(0)
                if (!text.isNullOrEmpty()) onCommitString(text.toString())
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val next = text?.toString().orEmpty()
                val prev = composing
                when {
                    next.length >= prev.length && next.startsWith(prev) -> {
                        // Region grew (or was re-sent identically): emit only the new suffix.
                        if (next.length > prev.length) onCommitString(next.substring(prev.length))
                    }
                    prev.startsWith(next) -> {
                        // Region shrank from the tail: delete the removed suffix.
                        if (prev.length > next.length) onBackspaceCount(prev.length - next.length)
                    }
                    else -> {
                        // Region was rewritten in place: delete it fully and re-emit.
                        if (prev.isNotEmpty()) onBackspaceCount(prev.length)
                        if (next.isNotEmpty()) onCommitString(next)
                    }
                }
                composing = next
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                // In a real editor this deletes text OUTSIDE the composing region; the region
                // itself survives (the next setComposingText still REPLACES the old region).
                // In the guest the region was already streamed as literal text at the tail,
                // so editor-equivalent deletion is: remove (beforeLength + region) chars,
                // then re-emit the region — net effect deletes exactly the pre-region chars
                // and keeps the composition intact for the next composing update.
                if (beforeLength > 0) {
                    val comp = composing
                    if (comp.isNotEmpty()) {
                        onBackspaceCount(beforeLength + comp.length)
                        onCommitString(comp)
                    } else {
                        onBackspaceCount(beforeLength)
                    }
                }
                return true
            }

            override fun finishComposingText(): Boolean {
                // The composition was already streamed to the guest delta-by-delta;
                // finalizing it means ACCEPT it as committed — no deletion, no re-emit.
                // Without this override the stale region made the NEXT composition
                // full-replace the finalized word ("hello"+"w" -> "w").
                composing = ""
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                // Backspace keycodes while a composition is active delete from the
                // composition tail in the guest — keep our region tracking in sync so
                // the next composing update diffs against the true guest state.
                if (event.action == KeyEvent.ACTION_DOWN &&
                    event.keyCode == KeyEvent.KEYCODE_DEL &&
                    composing.isNotEmpty()
                ) {
                    composing = composing.dropLast(1)
                }
                if (onImeKeyEvent(event)) return true
                return super.sendKeyEvent(event)
            }
        }
    }
}

object X11KeyTranslator {
    const val EVDEV_ESC = 1
    const val EVDEV_BACKSPACE = 14
    const val EVDEV_TAB = 15
    const val EVDEV_ENTER = 28
    const val EVDEV_CTRL_L = 29
    const val EVDEV_SHIFT_L = 42
    const val EVDEV_ALT_L = 56
    const val EVDEV_UP = 103
    const val EVDEV_LEFT = 105
    const val EVDEV_RIGHT = 106
    const val EVDEV_DOWN = 108

    /** Maps printable ASCII + control chars to Pair(needsShift, evdevScancode). */
    fun charToEvdev(ch: Char): Pair<Boolean, Int>? = when (ch) {
        '\n', '\r' -> false to EVDEV_ENTER
        '\t' -> false to EVDEV_TAB
        '\b' -> false to EVDEV_BACKSPACE
        ' ' -> false to 57
        '1' -> false to 2; '!' -> true to 2
        '2' -> false to 3; '@' -> true to 3
        '3' -> false to 4; '#' -> true to 4
        '4' -> false to 5; '$' -> true to 5
        '5' -> false to 6; '%' -> true to 6
        '6' -> false to 7; '^' -> true to 7
        '7' -> false to 8; '&' -> true to 8
        '8' -> false to 9; '*' -> true to 9
        '9' -> false to 10; '(' -> true to 10
        '0' -> false to 11; ')' -> true to 11
        '-' -> false to 12; '_' -> true to 12
        '=' -> false to 13; '+' -> true to 13
        'q' -> false to 16; 'Q' -> true to 16
        'w' -> false to 17; 'W' -> true to 17
        'e' -> false to 18; 'E' -> true to 18
        'r' -> false to 19; 'R' -> true to 19
        't' -> false to 20; 'T' -> true to 20
        'y' -> false to 21; 'Y' -> true to 21
        'u' -> false to 22; 'U' -> true to 22
        'i' -> false to 23; 'I' -> true to 23
        'o' -> false to 24; 'O' -> true to 24
        'p' -> false to 25; 'P' -> true to 25
        '[' -> false to 26; '{' -> true to 26
        ']' -> false to 27; '}' -> true to 27
        'a' -> false to 30; 'A' -> true to 30
        's' -> false to 31; 'S' -> true to 31
        'd' -> false to 32; 'D' -> true to 32
        'f' -> false to 33; 'F' -> true to 33
        'g' -> false to 34; 'G' -> true to 34
        'h' -> false to 35; 'H' -> true to 35
        'j' -> false to 36; 'J' -> true to 36
        'k' -> false to 37; 'K' -> true to 37
        'l' -> false to 38; 'L' -> true to 38
        ';' -> false to 39; ':' -> true to 39
        '\'' -> false to 40; '"' -> true to 40
        '`' -> false to 41; '~' -> true to 41
        '\\' -> false to 43; '|' -> true to 43
        'z' -> false to 44; 'Z' -> true to 44
        'x' -> false to 45; 'X' -> true to 45
        'c' -> false to 46; 'C' -> true to 46
        'v' -> false to 47; 'V' -> true to 47
        'b' -> false to 48; 'B' -> true to 48
        'n' -> false to 49; 'N' -> true to 49
        'm' -> false to 50; 'M' -> true to 50
        ',' -> false to 51; '<' -> true to 51
        '.' -> false to 52; '>' -> true to 52
        '/' -> false to 53; '?' -> true to 53
        else -> null
    }

    fun androidKeyToEvdev(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_ESCAPE -> EVDEV_ESC
        KeyEvent.KEYCODE_1 -> 2; KeyEvent.KEYCODE_2 -> 3; KeyEvent.KEYCODE_3 -> 4; KeyEvent.KEYCODE_4 -> 5
        KeyEvent.KEYCODE_5 -> 6; KeyEvent.KEYCODE_6 -> 7; KeyEvent.KEYCODE_7 -> 8; KeyEvent.KEYCODE_8 -> 9
        KeyEvent.KEYCODE_9 -> 10; KeyEvent.KEYCODE_0 -> 11; KeyEvent.KEYCODE_MINUS -> 12; KeyEvent.KEYCODE_EQUALS -> 13
        KeyEvent.KEYCODE_DEL -> EVDEV_BACKSPACE; KeyEvent.KEYCODE_TAB -> EVDEV_TAB
        KeyEvent.KEYCODE_Q -> 16; KeyEvent.KEYCODE_W -> 17; KeyEvent.KEYCODE_E -> 18; KeyEvent.KEYCODE_R -> 19
        KeyEvent.KEYCODE_T -> 20; KeyEvent.KEYCODE_Y -> 21; KeyEvent.KEYCODE_U -> 22; KeyEvent.KEYCODE_I -> 23
        KeyEvent.KEYCODE_O -> 24; KeyEvent.KEYCODE_P -> 25; KeyEvent.KEYCODE_LEFT_BRACKET -> 26; KeyEvent.KEYCODE_RIGHT_BRACKET -> 27
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> EVDEV_ENTER
        KeyEvent.KEYCODE_CTRL_LEFT -> EVDEV_CTRL_L; KeyEvent.KEYCODE_CTRL_RIGHT -> 97
        KeyEvent.KEYCODE_A -> 30; KeyEvent.KEYCODE_S -> 31; KeyEvent.KEYCODE_D -> 32; KeyEvent.KEYCODE_F -> 33
        KeyEvent.KEYCODE_G -> 34; KeyEvent.KEYCODE_H -> 35; KeyEvent.KEYCODE_J -> 36; KeyEvent.KEYCODE_K -> 37
        KeyEvent.KEYCODE_L -> 38; KeyEvent.KEYCODE_SEMICOLON -> 39; KeyEvent.KEYCODE_APOSTROPHE -> 40; KeyEvent.KEYCODE_GRAVE -> 41
        KeyEvent.KEYCODE_SHIFT_LEFT -> EVDEV_SHIFT_L; KeyEvent.KEYCODE_BACKSLASH -> 43
        KeyEvent.KEYCODE_Z -> 44; KeyEvent.KEYCODE_X -> 45; KeyEvent.KEYCODE_C -> 46; KeyEvent.KEYCODE_V -> 47
        KeyEvent.KEYCODE_B -> 48; KeyEvent.KEYCODE_N -> 49; KeyEvent.KEYCODE_M -> 50; KeyEvent.KEYCODE_COMMA -> 51
        KeyEvent.KEYCODE_PERIOD -> 52; KeyEvent.KEYCODE_SLASH -> 53; KeyEvent.KEYCODE_SHIFT_RIGHT -> 54
        KeyEvent.KEYCODE_ALT_LEFT -> EVDEV_ALT_L; KeyEvent.KEYCODE_ALT_RIGHT -> 100
        KeyEvent.KEYCODE_SPACE -> 57; KeyEvent.KEYCODE_CAPS_LOCK -> 58
        KeyEvent.KEYCODE_F1 -> 59; KeyEvent.KEYCODE_F2 -> 60; KeyEvent.KEYCODE_F3 -> 61; KeyEvent.KEYCODE_F4 -> 62
        KeyEvent.KEYCODE_F5 -> 63; KeyEvent.KEYCODE_F6 -> 64; KeyEvent.KEYCODE_F7 -> 65; KeyEvent.KEYCODE_F8 -> 66
        KeyEvent.KEYCODE_F9 -> 67; KeyEvent.KEYCODE_F10 -> 68; KeyEvent.KEYCODE_F11 -> 87; KeyEvent.KEYCODE_F12 -> 88
        KeyEvent.KEYCODE_MOVE_HOME -> 102; KeyEvent.KEYCODE_DPAD_UP -> EVDEV_UP; KeyEvent.KEYCODE_PAGE_UP -> 104
        KeyEvent.KEYCODE_DPAD_LEFT -> EVDEV_LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> EVDEV_RIGHT
        KeyEvent.KEYCODE_MOVE_END -> 107; KeyEvent.KEYCODE_DPAD_DOWN -> EVDEV_DOWN; KeyEvent.KEYCODE_PAGE_DOWN -> 109
        KeyEvent.KEYCODE_INSERT -> 110; KeyEvent.KEYCODE_FORWARD_DEL -> 111
        else -> 0
    }
}
