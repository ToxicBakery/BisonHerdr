package com.toxicbakery.app.bison.common.terminal

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity

/**
 * Gives the terminal the keyboard focus when a selection starts, so that the clipboard keys of a hardware keyboard work
 * after a mouse drag.
 *
 * The focus goes to the terminal itself and not to its hidden text field, because the text field opens the software
 * keyboard. When the text field already has the focus, it keeps it. While the software keyboard is open, a different
 * text field uses it, for example the prompt composer, and this modifier then does not take the focus.
 *
 * Without a selection, the terminal is not a stop of the Tab key.
 */
@Composable
internal fun Modifier.terminalSelectionFocus(hasSelection: Boolean): Modifier {
    val focusRequester = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    var isFocused by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val ime = WindowInsets.ime

    LaunchedEffect(hasSelection) {
        if (hasSelection && !hasFocus && ime.getBottom(density) == 0) {
            val _ = runCatching { focusRequester.requestFocus() }
        }
    }
    return this
        .focusRequester(focusRequester)
        .onFocusChanged {
            hasFocus = it.hasFocus
            isFocused = it.isFocused
        }
        .focusProperties { canFocus = hasSelection || isFocused }
        .focusTarget()
}
