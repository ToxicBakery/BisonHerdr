package com.toxicbakery.app.bison.common.platform

import androidx.compose.ui.input.key.KeyEvent
import android.view.KeyEvent as AndroidKeyEvent

private const val CHORD_META_MASK = AndroidKeyEvent.META_CTRL_MASK or AndroidKeyEvent.META_ALT_MASK

internal actual fun KeyEvent.plainCharacter(): Int =
    nativeKeyEvent.getUnicodeChar(nativeKeyEvent.metaState and CHORD_META_MASK.inv())

internal actual fun KeyEvent.latinLetter(): Char? {
    val offset = nativeKeyEvent.keyCode - AndroidKeyEvent.KEYCODE_A
    return if (offset in 0 until 26) 'a' + offset else null
}
