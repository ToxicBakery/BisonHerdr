package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable

/**
 * Keeps the keyboard focus during a mouse press, while this function is in the composition.
 *
 * Compose clears the focus after each mouse press outside the focused element. The terminal types into a hidden text
 * field with almost no size, so each mouse press in the terminal clears its focus. When the field gets the focus back,
 * the software keyboard can open. The terminal then gets smaller, and a text selection goes away.
 */
@Composable
internal expect fun KeepFocusOnMousePress()
