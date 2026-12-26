package com.toxicbakery.app.bison.common.platform

import androidx.compose.ui.input.key.KeyEvent

/** Returns the character that this key gives with no Ctrl and no Alt, or 0 when it gives none. Shift stays active. */
internal expect fun KeyEvent.plainCharacter(): Int

/** Returns the lowercase Latin letter at the position of this key, or null when the key is not a letter key. */
internal expect fun KeyEvent.latinLetter(): Char?
