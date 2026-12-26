package com.toxicbakery.app.bison.common.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame

/**
 * Selects the frame that the terminal shows during a selection.
 *
 * The app gets a new frame some times in each second, and a program that writes output moves the text. A selection has
 * grid positions, so it would then be on different text. Thus the terminal keeps the frame of the start of the
 * selection until the selection ends.
 *
 * The kept frame is not valid when the layout changes: a different size, workspace, tab, or pane. Then the terminal
 * shows the new frame, and the selection must go away.
 */
internal class TerminalSelectionFrame {
    private var kept: PaneSurfaceFrame? = null

    /** The result of [next]. When [selectionLost] is true, the caller must remove the selection. */
    data class Shown(
        val frame: PaneSurfaceFrame?,
        val selectionLost: Boolean,
    )

    /** Returns the frame to show for the newest frame [live] and the current [selection]. */
    fun next(live: PaneSurfaceFrame?, selection: TerminalSelectionRange?): Shown {
        val current = kept
        return when {
            selection == null -> {
                kept = live
                Shown(live, selectionLost = false)
            }

            live != null && current != null && hasSameLayout(live, current) &&
                current.panes.any { it.paneId == selection.paneId } -> Shown(current, selectionLost = false)

            else -> {
                kept = live
                Shown(live, selectionLost = true)
            }
        }
    }

    private fun hasSameLayout(a: PaneSurfaceFrame, b: PaneSurfaceFrame): Boolean =
        a.frame.width == b.frame.width &&
            a.frame.height == b.frame.height &&
            a.popup?.terminalId == b.popup?.terminalId &&
            a.panes.map { it.paneId to it.rect } == b.panes.map { it.paneId to it.rect }
}

/**
 * Returns the frame that the terminal shows. During a [selection], it is the frame of the start of the selection. See
 * [TerminalSelectionFrame]. Calls [onSelectionLost] when the layout changes and the selection is not valid.
 */
@Composable
internal fun rememberSelectionFrame(
    liveFrame: PaneSurfaceFrame?,
    selection: TerminalSelectionRange?,
    onSelectionLost: () -> Unit,
): PaneSurfaceFrame? {
    val holder = remember { TerminalSelectionFrame() }
    val shown = holder.next(liveFrame, selection)
    val currentOnSelectionLost by rememberUpdatedState(onSelectionLost)
    LaunchedEffect(shown.selectionLost, selection) {
        if (shown.selectionLost) currentOnSelectionLost()
    }
    return shown.frame
}
