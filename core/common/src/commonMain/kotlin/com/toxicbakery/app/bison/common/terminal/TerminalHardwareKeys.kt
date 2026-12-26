package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import com.toxicbakery.app.bison.common.platform.combineAccent
import com.toxicbakery.app.bison.protocol.ClientKeyCode

/**
 * Sends the keys of a hardware keyboard to the terminal before the software keyboard gets them.
 *
 * Android gives each key to the software keyboard first, also while that keyboard is closed. The software keyboard can
 * then return a key in two ways: as a key that it did not use, or as a new key event. The two ways have no common
 * order. Thus the letters of fast input can change places, for example `hoec` for `echo`. With this modifier, all keys
 * go one way.
 *
 * A software keyboard can also send special keys, for example Backspace. These keys do not come from the hardware, so
 * the preview handler gets them.
 */
internal fun Modifier.terminalHardwareKeys(
    keyText: HardwareKeyText,
    onTextInput: (text: String) -> Unit,
    onSpecialKey: (keyCode: ClientKeyCode) -> Unit,
): Modifier {
    fun sendSpecialKey(event: KeyEvent): Boolean {
        val keyCode = terminalSpecialKey(event.key) ?: return false
        if (event.type == KeyEventType.KeyDown) onSpecialKey(keyCode)
        return true
    }

    fun sendText(event: KeyEvent): Boolean {
        val unicodeChar = event.utf16CodePoint
        if (!HardwareKeyText.isText(unicodeChar)) return false
        if (event.type == KeyEventType.KeyDown) keyText.onKeyDown(unicodeChar)?.let(onTextInput)
        return true
    }

    return onInterceptKeyBeforeSoftKeyboard { sendSpecialKey(it) || sendText(it) }
        .onPreviewKeyEvent(::sendSpecialKey)
}

/** Gives a key to [onKey] before the children of this element and the software keyboard get it. */
internal fun Modifier.onFirstKeyEvent(onKey: (KeyEvent) -> Boolean): Modifier =
    onPreInterceptKeyBeforeSoftKeyboard(onKey).onPreviewKeyEvent(onKey)

/** Returns the terminal key of [key], or null when [key] has no terminal key, for example a letter. */
internal fun terminalSpecialKey(key: Key): ClientKeyCode? = when (key) {
    Key.Enter, Key.NumPadEnter -> ClientKeyCode.Enter
    Key.Backspace -> ClientKeyCode.Backspace
    Key.Delete -> ClientKeyCode.Delete
    Key.Insert -> ClientKeyCode.Insert
    Key.Tab -> ClientKeyCode.Tab
    Key.Escape -> ClientKeyCode.Escape
    Key.DirectionUp -> ClientKeyCode.Up
    Key.DirectionDown -> ClientKeyCode.Down
    Key.DirectionLeft -> ClientKeyCode.Left
    Key.DirectionRight -> ClientKeyCode.Right
    Key.MoveHome -> ClientKeyCode.Home
    Key.MoveEnd -> ClientKeyCode.End
    Key.PageUp -> ClientKeyCode.PageUp
    Key.PageDown -> ClientKeyCode.PageDown
    else -> null
}

/**
 * Gives the text of the keys of a hardware keyboard.
 *
 * On some keyboards, an accent key gives no text of its own: `´` and then `e` give `é`. This class keeps the accent
 * until the next key. [combine] returns the character of an accent and a letter, or 0 when there is none.
 */
internal class HardwareKeyText(
    private val combine: (accent: Int, character: Int) -> Int = ::combineAccent,
) {
    private var accent = 0

    /** Returns the text of a key with the Android value [unicodeChar], or null while an accent waits for its letter. */
    fun onKeyDown(unicodeChar: Int): String? {
        val character = unicodeChar and CHARACTER_MASK
        val waitingAccent = accent
        if (waitingAccent == 0 && unicodeChar and ACCENT_FLAG != 0) {
            accent = character
            return null
        }
        accent = 0
        val combined = if (waitingAccent == 0) 0 else combine(waitingAccent, character)
        return codePointText(if (combined == 0) character else combined)
    }

    companion object {
        /** The flag that Android sets in the value of an accent key (`KeyCharacterMap.COMBINING_ACCENT`). */
        private const val ACCENT_FLAG = Int.MIN_VALUE
        private const val CHARACTER_MASK = Int.MAX_VALUE
        private const val FIRST_SUPPLEMENTARY = 0x10000
        private const val LAST_CODE_POINT = 0x10FFFF

        /** Returns true when a key with the value [unicodeChar] gives text. A key with Ctrl has the value 0. */
        fun isText(unicodeChar: Int): Boolean {
            val character = unicodeChar and CHARACTER_MASK
            return character in 1..LAST_CODE_POINT &&
                (character >= FIRST_SUPPLEMENTARY || !character.toChar().isISOControl())
        }

        private fun codePointText(codePoint: Int): String = if (codePoint < FIRST_SUPPLEMENTARY) {
            codePoint.toChar().toString()
        } else {
            val offset = codePoint - FIRST_SUPPLEMENTARY
            charArrayOf(
                (Char.MIN_HIGH_SURROGATE.code + (offset shr 10)).toChar(),
                (Char.MIN_LOW_SURROGATE.code + (offset and 0x3FF)).toChar(),
            ).concatToString()
        }
    }
}
