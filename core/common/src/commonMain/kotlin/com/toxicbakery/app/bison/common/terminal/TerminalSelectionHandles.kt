package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope

/** An end of a selection that the user can drag. */
internal enum class TerminalSelectionEnd { Start, End }

/** The canvas positions of the two handles of a selection. Each value is the center of a circle. */
internal data class TerminalSelectionHandles(
    val start: Offset,
    val end: Offset,
) {
    /**
     * Returns the handle that is nearest to [position], or null when the two handles are more than [reachPx] away. The
     * reach is larger than the circle, so that a finger can hold it.
     */
    fun nearest(position: Offset, reachPx: Float): TerminalSelectionEnd? {
        val toStart = (position - start).getDistance()
        val toEnd = (position - end).getDistance()
        return when {
            minOf(toStart, toEnd) > reachPx -> null
            toStart < toEnd -> TerminalSelectionEnd.Start
            else -> TerminalSelectionEnd.End
        }
    }
}

/**
 * Returns the handles of [range] for a circle of [radiusPx].
 *
 * The start handle is below the left edge of the first cell, and the end handle is below the right edge of the last
 * cell. Thus the finger does not cover the text of the selection. A handle that does not fit below its row goes above
 * the row, and each handle stays fully in the canvas. Returns null when the canvas shows no cell.
 */
internal fun terminalSelectionHandles(
    range: TerminalSelectionRange,
    fit: TerminalGridFit,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    radiusPx: Float,
): TerminalSelectionHandles? {
    val diameterPx = radiusPx * 2f
    if (fit.isEmpty || canvasWidthPx < diameterPx || canvasHeightPx < diameterPx) return null

    fun center(xPx: Float, row: Int): Offset {
        val belowPx = fit.rowTopPx(row + 1) + radiusPx
        val yPx = if (belowPx + radiusPx <= canvasHeightPx) belowPx else fit.rowTopPx(row) - radiusPx
        return Offset(
            x = xPx.coerceIn(radiusPx, canvasWidthPx - radiusPx),
            y = yPx.coerceIn(radiusPx, canvasHeightPx - radiusPx),
        )
    }
    return TerminalSelectionHandles(
        start = center(fit.columnLeftPx(range.startCol) - radiusPx, range.startRow),
        end = center(fit.columnLeftPx(range.endCol + 1) + radiusPx, range.endRow),
    )
}

/**
 * Converts the positions of a finger that holds a handle to positions in the text.
 *
 * The handle is next to the text, so the text position is the finger position plus the distance at [down]. Near an edge
 * of the canvas, that distance becomes smaller, and it is zero at the edge. If not, the finger must leave the screen to
 * get to the first column, because the start handle is to the left of its cell.
 *
 * [down] is the first position of the finger, and [text] is the center of the cell that the handle moves. [edgePx] is
 * the width of the zone at an edge.
 */
internal class TerminalHandleDrag(
    private val down: Offset,
    private val text: Offset,
    private val canvasWidthPx: Float,
    private val canvasHeightPx: Float,
    private val edgePx: Float,
) {
    fun textAt(finger: Offset): Offset = Offset(
        x = textAt(finger.x, down.x, text.x, canvasWidthPx),
        y = textAt(finger.y, down.y, text.y, canvasHeightPx),
    )

    private fun textAt(finger: Float, down: Float, text: Float, canvas: Float): Float {
        val distance = text - down
        // The edge that the text gets to before the finger.
        fun toEdge(position: Float) = if (distance > 0f) position else canvas - position
        val zone = minOf(edgePx, toEdge(down)).coerceAtLeast(1f)
        return finger + distance * (toEdge(finger) / zone).coerceIn(0f, 1f)
    }
}

/**
 * Returns the top of the toolbar of a selection, in the canvas.
 *
 * The toolbar goes above the selection. When it does not fit there, it goes below. When it does not fit there, it goes
 * to the center of the canvas. [marginPx] keeps the toolbar away from the handles.
 */
internal fun terminalSelectionToolbarTop(
    selectionTopPx: Float,
    selectionBottomPx: Float,
    toolbarHeightPx: Float,
    canvasHeightPx: Float,
    marginPx: Float,
): Float {
    val above = selectionTopPx - marginPx - toolbarHeightPx
    val below = selectionBottomPx + marginPx
    return when {
        above >= 0f -> above
        below + toolbarHeightPx <= canvasHeightPx -> below
        else -> maxOf(0f, (canvasHeightPx - toolbarHeightPx) / 2f)
    }
}

/** Draws the highlight of [rows]. The caller moves the origin to the cell (0, 0) of the grid. */
internal fun DrawScope.drawSelectionRows(
    rows: List<TerminalSelectionRow>,
    cellWidth: Float,
    cellHeight: Float,
    color: Color,
) {
    rows.forEach { row ->
        drawRect(
            color = color,
            topLeft = Offset(row.firstCol * cellWidth, row.row * cellHeight),
            size = Size((row.lastCol - row.firstCol + 1) * cellWidth, cellHeight),
        )
    }
}

/** Draws the two handles in canvas positions. */
internal fun DrawScope.drawSelectionHandles(
    handles: TerminalSelectionHandles,
    radiusPx: Float,
    color: Color,
    ringColor: Color,
) {
    for (center in listOf(handles.start, handles.end)) {
        drawCircle(color = ringColor, radius = radiusPx, center = center)
        drawCircle(color = color, radius = radiusPx * 0.82f, center = center)
    }
}
