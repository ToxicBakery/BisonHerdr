package com.toxicbakery.app.bison.common.platform

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.utf16CodePoint

/** The desktop gives a letter with Ctrl as its control character, for example 3 for `c`. */
internal actual fun KeyEvent.plainCharacter(): Int =
    utf16CodePoint.let { if (it in 1..26) 'a'.code + it - 1 else it }

internal actual fun KeyEvent.latinLetter(): Char? = null
