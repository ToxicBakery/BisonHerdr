package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable

/**
 * Returns true while the device has a hardware keyboard that the user can type on. The value changes when the user
 * connects or removes a keyboard.
 */
@Composable
internal expect fun hasHardwareKeyboard(): Boolean
