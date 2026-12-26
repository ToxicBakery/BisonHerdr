package com.toxicbakery.app.bison.common.platform

import android.view.KeyCharacterMap

internal actual fun combineAccent(accent: Int, character: Int): Int = KeyCharacterMap.getDeadChar(accent, character)
