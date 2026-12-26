package com.toxicbakery.app.bison.common.platform

/** The desktop has no software keyboard, and the desktop system combines the accent itself. */
internal actual fun combineAccent(accent: Int, character: Int): Int = 0
