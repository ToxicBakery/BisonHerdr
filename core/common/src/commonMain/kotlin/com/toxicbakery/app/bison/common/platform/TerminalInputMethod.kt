package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable

/**
 * Makes the software keyboard send raw text to the text field in [content].
 *
 * Use it only for the hidden text field of the terminal. Each character goes to the host at once, so a keyboard that
 * corrects, suggests, or composes words changes text that the host already has.
 *
 * On Android, the keyboard gets the input type of a visible password with no suggestions. `KeyboardOptions` cannot
 * ask for this: with `autoCorrectEnabled = false`, Compose only leaves out a flag, and Gboard continues to correct
 * words. The input type is a hint, and a keyboard can ignore it. Thus the edits of the keyboard also go through
 * [com.toxicbakery.app.bison.common.terminal.KeyboardTextModel]: a changed word then replaces the old word on the
 * host, and does not come after it.
 *
 * The desktop has no software keyboard, and [content] gets no change there.
 */
@Composable
internal expect fun TerminalInputMethod(content: @Composable () -> Unit)
