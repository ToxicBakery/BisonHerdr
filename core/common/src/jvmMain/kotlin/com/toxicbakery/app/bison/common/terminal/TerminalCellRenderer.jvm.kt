package com.toxicbakery.app.bison.common.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextMeasurer

@Composable
internal actual fun rememberTerminalCellRenderer(
    textMeasurer: TextMeasurer,
): TerminalCellRenderer = remember(textMeasurer) {
    ComposeTerminalCellRenderer(textMeasurer)
}
