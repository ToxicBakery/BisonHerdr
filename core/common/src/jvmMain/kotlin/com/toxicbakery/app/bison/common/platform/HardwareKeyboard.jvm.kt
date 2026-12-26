package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable

/** A desktop computer always has a keyboard. */
@Composable
internal actual fun hasHardwareKeyboard(): Boolean = true
