package com.toxicbakery.app.bison.common.terminal

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane

/** The radius of a selection handle. */
internal val TerminalSelectionHandleRadius = 10.dp

/** The distance at which a finger takes a handle. The touch target is then 48 dp wide. */
private val HandleTouchReach = 24.dp

/** The distance at which a mouse takes a handle. A mouse is more accurate, and a near drag must start a selection. */
private val HandleMouseReach = 12.dp

/** The zone at an edge of the canvas in which a handle comes nearer to the finger. */
private val HandleEdgeZone = 48.dp

/** The movement that makes a mouse press a drag. The touch slop is too large for a mouse. */
private val MouseDragSlop = 3.dp

/**
 * What the selection gestures read from the terminal, and what they change. The gestures run in a `pointerInput` block
 * that does not start again, so each function must return the newest value.
 */
internal interface TerminalSelectionTarget {
    val frame: PaneSurfaceFrame?
    val fit: TerminalGridFit
    val selection: TerminalSelectionRange?

    fun onSelectionChanged(selection: TerminalSelectionRange)

    /** Called when a drag starts to change the selection, and when it ends. */
    fun onDraggingChanged(isDragging: Boolean)

    /** Called when a touch starts a selection, so that the device can vibrate. */
    fun onLongPress()
}

private enum class PressResult { LongPress, Moved, Ended }

/**
 * Selects terminal text:
 * - Touch: a long press selects the word. The finger can then move, with no lift, to select more text.
 * - Touch or mouse: a drag of a handle moves that end of the selection.
 * - Mouse or touchpad: a drag with the primary button selects the text. A long press selects the word.
 * - Mouse or touchpad: a press of the secondary button selects the word, and the toolbar then shows Copy and Paste.
 *
 * This detector must get each event before the tap detector and the scroll detector of the canvas. It takes an event
 * only when the gesture is one of these gestures, so a tap, a double tap, a scroll, and a pinch continue to work.
 */
internal suspend fun PointerInputScope.detectTerminalSelection(target: TerminalSelectionTarget) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val isMouse = down.type == PointerType.Mouse
        val handle = handleAt(target, down.position, reachPx = (if (isMouse) HandleMouseReach else HandleTouchReach).toPx())
        when {
            isMouse && currentEvent.buttons.isSecondaryPressed -> {
                down.consume()
                if (target.selection == null) selectWord(target, down.position)
                dragUntilUp(down.id) {}
            }

            handle != null -> {
                down.consume()
                dragHandle(target, down, handle)
            }

            else -> when (awaitPress(down, slopPx = if (isMouse) MouseDragSlop.toPx() else viewConfiguration.touchSlop)) {
                PressResult.LongPress -> {
                    if (!isMouse) target.onLongPress()
                    selectWord(target, down.position)?.let { word -> dragSelection(target, down.id, anchor = word) }
                }

                PressResult.Moved -> if (isMouse) {
                    firstCellRange(target, down.position)?.let { cell ->
                        dragSelection(target, down.id, anchor = cell, firstPosition = currentEvent.changes.first().position)
                    }
                }

                PressResult.Ended -> Unit
            }
        }
    }
}

/**
 * Waits for the end of the press [down]. A second finger ends the press, because it starts a pinch. This function takes
 * no event.
 */
private suspend fun AwaitPointerEventScope.awaitPress(down: PointerInputChange, slopPx: Float): PressResult = try {
    withTimeout(viewConfiguration.longPressTimeoutMillis) {
        var result: PressResult? = null
        while (result == null) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id }
            result = when {
                change == null || !change.pressed || event.changes.count { it.pressed } > 1 -> PressResult.Ended
                (change.position - down.position).getDistance() > slopPx -> PressResult.Moved
                else -> null
            }
        }
        result
    }
} catch (_: PointerEventTimeoutCancellationException) {
    PressResult.LongPress
}

/** Takes each event until the pointer [id] goes up, and gives each position to [onMove]. */
private suspend fun AwaitPointerEventScope.dragUntilUp(id: PointerId, onMove: (Offset) -> Unit) {
    while (true) {
        val event = awaitPointerEvent()
        event.changes.forEach { it.consume() }
        val change = event.changes.firstOrNull { it.id == id }
        if (change == null || !change.pressed) return
        onMove(change.position)
    }
}

private suspend fun AwaitPointerEventScope.dragSelection(
    target: TerminalSelectionTarget,
    id: PointerId,
    anchor: TerminalSelectionRange,
    firstPosition: Offset? = null,
) {
    val drag = TerminalSelectionDrag(anchor)
    fun moveTo(position: Offset) {
        val cell = target.fit.nearestCellAt(position.x, position.y) ?: return
        val cells = target.frame?.cellsOfPane(anchor.paneId) ?: return
        val range = drag.rangeTo(cell, cells)
        if (range != target.selection) target.onSelectionChanged(range)
    }
    target.onDraggingChanged(true)
    try {
        if (firstPosition != null) {
            currentEvent.changes.forEach { it.consume() }
            moveTo(firstPosition)
        }
        dragUntilUp(id, ::moveTo)
    } finally {
        target.onDraggingChanged(false)
    }
}

private suspend fun AwaitPointerEventScope.dragHandle(
    target: TerminalSelectionTarget,
    down: PointerInputChange,
    handle: TerminalSelectionEnd,
) {
    val range = target.selection ?: return
    val moved = when (handle) {
        TerminalSelectionEnd.Start -> TerminalGridCell(col = range.startCol, row = range.startRow)
        TerminalSelectionEnd.End -> TerminalGridCell(col = range.endCol, row = range.endRow)
    }
    val anchor = when (handle) {
        TerminalSelectionEnd.Start -> range.copy(startCol = range.endCol, startRow = range.endRow)
        TerminalSelectionEnd.End -> range.copy(endCol = range.startCol, endRow = range.startRow)
    }
    val fit = target.fit
    val handleDrag = TerminalHandleDrag(
        down = down.position,
        text = Offset(
            x = fit.columnLeftPx(moved.col) + fit.cellWidthPx / 2f,
            y = fit.rowTopPx(moved.row) + fit.cellHeightPx / 2f,
        ),
        canvasWidthPx = size.width.toFloat(),
        canvasHeightPx = size.height.toFloat(),
        edgePx = HandleEdgeZone.toPx(),
    )
    val drag = TerminalSelectionDrag(anchor)
    target.onDraggingChanged(true)
    try {
        dragUntilUp(down.id) { position ->
            val end = handleDrag.textAt(position)
            val cell = target.fit.nearestCellAt(end.x, end.y)
            val cells = target.frame?.cellsOfPane(range.paneId)
            if (cell != null && cells != null) {
                val next = drag.rangeTo(cell, cells)
                if (next != target.selection) target.onSelectionChanged(next)
            }
        }
    } finally {
        target.onDraggingChanged(false)
    }
}

private fun AwaitPointerEventScope.handleAt(
    target: TerminalSelectionTarget,
    position: Offset,
    reachPx: Float,
): TerminalSelectionEnd? = target.selection?.let { range ->
    terminalSelectionHandles(
        range = range,
        fit = target.fit,
        canvasWidthPx = size.width.toFloat(),
        canvasHeightPx = size.height.toFloat(),
        radiusPx = TerminalSelectionHandleRadius.toPx(),
    )?.nearest(position, reachPx)
}

/** Returns the pane and the cell at [position], or null when the canvas shows no pane there. */
private fun paneAt(target: TerminalSelectionTarget, position: Offset): Pair<PaneSurfacePane, TerminalGridCell>? {
    val cell = target.fit.nearestCellAt(position.x, position.y) ?: return null
    val panes = target.frame?.panes.orEmpty()
    val pane = panes.firstOrNull { it.rect.contains(cell.col, cell.row) } ?: panes.firstOrNull { it.focused }
    return pane?.let { it to cell }
}

/** Selects the word at [position] and returns its range. */
private fun selectWord(target: TerminalSelectionTarget, position: Offset): TerminalSelectionRange? {
    val (pane, cell) = paneAt(target, position) ?: return null
    return target.frame?.wordAt(pane, cell)?.also(target::onSelectionChanged)
}

private fun firstCellRange(target: TerminalSelectionTarget, position: Offset): TerminalSelectionRange? {
    val (pane, pressed) = paneAt(target, position) ?: return null
    val cell = target.frame?.cellsOfPane(pane.paneId)?.nearest(pressed) ?: return null
    return TerminalSelectionRange(
        paneId = pane.paneId,
        startCol = cell.col,
        startRow = cell.row,
        endCol = cell.col,
        endRow = cell.row,
    )
}
