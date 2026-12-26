package com.toxicbakery.app.bison.common.platform

/** Returns the Unicode character of [accent] with [character], for example `é`, or 0 when there is none. */
internal expect fun combineAccent(accent: Int, character: Int): Int
