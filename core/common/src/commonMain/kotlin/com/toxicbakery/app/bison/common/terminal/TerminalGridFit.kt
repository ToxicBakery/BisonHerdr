package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The smallest font size of the terminal glyphs, in sp. */
internal const val MIN_TERMINAL_FONT_SP: Float = 7f

/** The largest font size of the terminal glyphs, in sp. */
internal const val MAX_TERMINAL_FONT_SP: Float = 28f

/** The smallest frame grid that the Herdr clients make (`RealHerdrSshClient` and the fake server). */
internal const val MIN_TERMINAL_GRID_COLS: Int = 20
internal const val MIN_TERMINAL_GRID_ROWS: Int = 8

/** The largest frame grid that the Herdr clients make. */
internal const val MAX_TERMINAL_GRID_COLS: Int = 300
internal const val MAX_TERMINAL_GRID_ROWS: Int = 150

/** Returns [fontSizeSp] in the range of the font sizes that the user can select. */
internal fun coerceTerminalFontSizeSp(fontSizeSp: Float): Float =
    fontSizeSp.coerceIn(MIN_TERMINAL_FONT_SP, MAX_TERMINAL_FONT_SP)

/**
 * A float division can give a result that is a small quantity below a full cell count. This tolerance, in cells,
 * keeps the last cell of a grid that fits exactly.
 */
private const val CELL_COUNT_TOLERANCE: Float = 0.001f

/** One cell of the frame grid. */
internal data class TerminalGridCell(
    val col: Int,
    val row: Int,
)

/**
 * The position of the frame grid in the terminal canvas. [fitTerminalGrid] makes it.
 *
 * All cells have the same size, and [scale] is the same for the width and the height. Thus the glyphs keep their
 * shape. The canvas shows only the cells from ([firstVisibleCol], [firstVisibleRow]), [visibleCols] wide and
 * [visibleRows] high. ([originXPx], [originYPx]) is the canvas position of the top left corner of the cell (0, 0).
 * This position is negative when the first visible cell is not the cell (0, 0).
 */
internal data class TerminalGridFit(
    /** The font size of the glyphs divided by the selected font size. The range is from the minimum scale to 1. */
    val scale: Float,
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    val originXPx: Float,
    val originYPx: Float,
    val firstVisibleCol: Int,
    val firstVisibleRow: Int,
    val visibleCols: Int,
    val visibleRows: Int,
) {
    /** True when the canvas shows no cell. The canvas then draws no frame content. */
    val isEmpty: Boolean get() = visibleCols <= 0 || visibleRows <= 0

    /** The canvas position of the left edge of the visible part of the grid. */
    val visibleLeftPx: Float get() = columnLeftPx(firstVisibleCol)

    /** The canvas position of the top edge of the visible part of the grid. */
    val visibleTopPx: Float get() = rowTopPx(firstVisibleRow)

    val visibleWidthPx: Float get() = visibleCols * cellWidthPx
    val visibleHeightPx: Float get() = visibleRows * cellHeightPx

    /** Returns the canvas position of the left edge of the column [col]. The column can be out of view. */
    fun columnLeftPx(col: Int): Float = originXPx + col * cellWidthPx

    /** Returns the canvas position of the top edge of the row [row]. The row can be out of view. */
    fun rowTopPx(row: Int): Float = originYPx + row * cellHeightPx

    /** Returns true when the canvas shows the cell ([col], [row]). */
    fun isVisible(col: Int, row: Int): Boolean =
        col >= firstVisibleCol && col < firstVisibleCol + visibleCols &&
            row >= firstVisibleRow && row < firstVisibleRow + visibleRows

    /**
     * Returns the visible cell at the canvas position ([xPx], [yPx]). Returns null when the position is not on a
     * visible cell.
     */
    fun cellAt(xPx: Float, yPx: Float): TerminalGridCell? {
        if (isEmpty || xPx.isNaN() || yPx.isNaN()) return null
        val col = floor((xPx - originXPx) / cellWidthPx).toInt()
        val row = floor((yPx - originYPx) / cellHeightPx).toInt()
        return if (isVisible(col, row)) TerminalGridCell(col, row) else null
    }

    /**
     * Returns the visible cell nearest to the canvas position ([xPx], [yPx]). A position outside the visible part
     * of the grid gives the cell on the nearest edge. Returns null only when the canvas shows no cell.
     */
    fun nearestCellAt(xPx: Float, yPx: Float): TerminalGridCell? {
        if (isEmpty || xPx.isNaN() || yPx.isNaN()) return null
        val col = floor((xPx - originXPx) / cellWidthPx).toInt()
        val row = floor((yPx - originYPx) / cellHeightPx).toInt()
        return TerminalGridCell(
            col = col.coerceIn(firstVisibleCol, firstVisibleCol + visibleCols - 1),
            row = row.coerceIn(firstVisibleRow, firstVisibleRow + visibleRows - 1),
        )
    }

    companion object {
        /** The fit of a canvas that shows no cell. */
        val EMPTY: TerminalGridFit = TerminalGridFit(
            scale = 1f,
            cellWidthPx = 0f,
            cellHeightPx = 0f,
            originXPx = 0f,
            originYPx = 0f,
            firstVisibleCol = 0,
            firstVisibleRow = 0,
            visibleCols = 0,
            visibleRows = 0,
        )
    }
}

/**
 * The frame size that the canvas requests from the Herdr client. [terminalGridRequest] makes it.
 * [cellWidthPx] and [cellHeightPx] are the size of one cell at the scale of the request.
 */
internal data class TerminalGridRequest(
    val cols: Int,
    val rows: Int,
    val cellWidthPx: Int,
    val cellHeightPx: Int,
)

/**
 * Returns the smallest scale of the glyphs for the selected font size [fontSizeSp]. At this scale, the font size is
 * [minFontSizeSp]. The result is a ratio of two sp values. Thus the font scale of the system does not change it.
 */
internal fun minTerminalScale(fontSizeSp: Float, minFontSizeSp: Float = MIN_TERMINAL_FONT_SP): Float =
    if (fontSizeSp > 0f && minFontSizeSp > 0f) min(1f, minFontSizeSp / fontSizeSp) else 1f

/**
 * Puts a frame grid of [frameCols] by [frameRows] cells into a canvas of [canvasWidthPx] by [canvasHeightPx].
 *
 * [cellWidthPx] and [cellHeightPx] are the size of one cell at the selected font size [fontSizeSp]. They contain
 * the display density and the font scale of the system.
 *
 * Rules:
 * - The scale is the same for the width and the height. It is 1 when the grid fits. If not, it is the largest
 *   scale at which the grid fits, but not below the scale of [minFontSizeSp].
 * - When the grid does not fit at the smallest scale, the canvas shows a part of the grid. The part has only full
 *   cells.
 * - The visible rows are the last rows when they contain [cursorRow], or when [cursorRow] is null. If not, the
 *   visible rows end at [cursorRow]. Thus the cursor row and the lines before it stay in view.
 * - The visible columns are the first columns when they contain [cursorCol], or when [cursorCol] is null. If not,
 *   the visible columns end at [cursorCol].
 * - The visible part of the grid is in the center of the canvas.
 *
 * Returns [TerminalGridFit.EMPTY] when the canvas, the cell, or the grid has no size, or when the canvas is smaller
 * than one cell at the smallest scale.
 */
internal fun fitTerminalGrid(
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    cellWidthPx: Float,
    cellHeightPx: Float,
    fontSizeSp: Float,
    frameCols: Int,
    frameRows: Int,
    cursorCol: Int? = null,
    cursorRow: Int? = null,
    minFontSizeSp: Float = MIN_TERMINAL_FONT_SP,
): TerminalGridFit {
    if (!isPositive(canvasWidthPx) || !isPositive(canvasHeightPx)) return TerminalGridFit.EMPTY
    if (!isPositive(cellWidthPx) || !isPositive(cellHeightPx)) return TerminalGridFit.EMPTY
    if (frameCols <= 0 || frameRows <= 0) return TerminalGridFit.EMPTY

    val minScale = minTerminalScale(fontSizeSp, minFontSizeSp)
    val fitScale = min(
        canvasWidthPx / (frameCols * cellWidthPx),
        canvasHeightPx / (frameRows * cellHeightPx),
    )
    val scale = fitScale.coerceIn(minScale, 1f)
    val scaledCellWidth = cellWidthPx * scale
    val scaledCellHeight = cellHeightPx * scale

    val visibleCols = min(frameCols, cellsThatFit(canvasWidthPx, scaledCellWidth))
    val visibleRows = min(frameRows, cellsThatFit(canvasHeightPx, scaledCellHeight))
    if (visibleCols <= 0 || visibleRows <= 0) return TerminalGridFit.EMPTY

    val firstCol = firstVisibleCol(cols = frameCols, visibleCols = visibleCols, cursorCol = cursorCol)
    val firstRow = firstVisibleRow(rows = frameRows, visibleRows = visibleRows, cursorRow = cursorRow)
    val marginX = max(0f, floor((canvasWidthPx - visibleCols * scaledCellWidth) / 2f))
    val marginY = max(0f, floor((canvasHeightPx - visibleRows * scaledCellHeight) / 2f))

    return TerminalGridFit(
        scale = scale,
        cellWidthPx = scaledCellWidth,
        cellHeightPx = scaledCellHeight,
        originXPx = marginX - firstCol * scaledCellWidth,
        originYPx = marginY - firstRow * scaledCellHeight,
        firstVisibleCol = firstCol,
        firstVisibleRow = firstRow,
        visibleCols = visibleCols,
        visibleRows = visibleRows,
    )
}

/**
 * Puts the grid of [frame] into the canvas. See [fitTerminalGrid]. Only a visible cursor moves the visible part of
 * the grid. A null [frame], a frame with no cell, and a frame with no cursor are permitted.
 */
internal fun fitTerminalGrid(
    frame: FrameData?,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    cellWidthPx: Float,
    cellHeightPx: Float,
    fontSizeSp: Float,
    minFontSizeSp: Float = MIN_TERMINAL_FONT_SP,
): TerminalGridFit {
    if (frame == null) return TerminalGridFit.EMPTY
    val cursor = frame.cursor?.takeIf { it.visible }
    return fitTerminalGrid(
        canvasWidthPx = canvasWidthPx,
        canvasHeightPx = canvasHeightPx,
        cellWidthPx = cellWidthPx,
        cellHeightPx = cellHeightPx,
        fontSizeSp = fontSizeSp,
        frameCols = frame.width.toInt(),
        frameRows = frame.height.toInt(),
        cursorCol = cursor?.x?.toInt(),
        cursorRow = cursor?.y?.toInt(),
        minFontSizeSp = minFontSizeSp,
    )
}

/**
 * Returns the frame size to request for a canvas of [canvasWidthPx] by [canvasHeightPx]. [cellWidthPx] and
 * [cellHeightPx] are the size of one cell at the selected font size [fontSizeSp].
 *
 * The Herdr clients make a frame of [MIN_TERMINAL_GRID_COLS] by [MIN_TERMINAL_GRID_ROWS] cells or more. When the
 * canvas is too small for that grid at the selected font size, the request uses the scale at which that grid fits,
 * but not below the scale of [minFontSizeSp]. The request then fills the canvas with cells of that scale, and
 * [fitTerminalGrid] gives the same scale for the frame of the request.
 *
 * Returns null when the canvas or the cell has no size, or when the canvas is smaller than one cell at the smallest
 * scale. The canvas then sends no request.
 */
internal fun terminalGridRequest(
    canvasWidthPx: Int,
    canvasHeightPx: Int,
    cellWidthPx: Int,
    cellHeightPx: Int,
    fontSizeSp: Float,
    minFontSizeSp: Float = MIN_TERMINAL_FONT_SP,
): TerminalGridRequest? {
    if (canvasWidthPx <= 0 || canvasHeightPx <= 0 || cellWidthPx <= 0 || cellHeightPx <= 0) return null

    val minScale = minTerminalScale(fontSizeSp, minFontSizeSp)
    val minGridScale = min(
        canvasWidthPx.toFloat() / (MIN_TERMINAL_GRID_COLS * cellWidthPx),
        canvasHeightPx.toFloat() / (MIN_TERMINAL_GRID_ROWS * cellHeightPx),
    )
    val scale = minGridScale.coerceIn(minScale, 1f)
    val scaledCellWidth = cellWidthPx * scale
    val scaledCellHeight = cellHeightPx * scale

    val cols = cellsThatFit(canvasWidthPx.toFloat(), scaledCellWidth)
    val rows = cellsThatFit(canvasHeightPx.toFloat(), scaledCellHeight)
    if (cols <= 0 || rows <= 0) return null

    return TerminalGridRequest(
        cols = cols.coerceIn(MIN_TERMINAL_GRID_COLS, MAX_TERMINAL_GRID_COLS),
        rows = rows.coerceIn(MIN_TERMINAL_GRID_ROWS, MAX_TERMINAL_GRID_ROWS),
        cellWidthPx = max(1, scaledCellWidth.roundToInt()),
        cellHeightPx = max(1, scaledCellHeight.roundToInt()),
    )
}

private fun isPositive(value: Float): Boolean = value > 0f && value != Float.POSITIVE_INFINITY

/** Returns the number of full cells of [cellPx] that fit into [extentPx]. */
private fun cellsThatFit(extentPx: Float, cellPx: Float): Int =
    floor(extentPx / cellPx + CELL_COUNT_TOLERANCE).toInt()

private fun firstVisibleRow(rows: Int, visibleRows: Int, cursorRow: Int?): Int {
    val lastRowsStart = rows - visibleRows
    if (lastRowsStart <= 0 || cursorRow == null) return max(0, lastRowsStart)
    val cursor = cursorRow.coerceIn(0, rows - 1)
    return if (cursor >= lastRowsStart) lastRowsStart else max(0, cursor - visibleRows + 1)
}

private fun firstVisibleCol(cols: Int, visibleCols: Int, cursorCol: Int?): Int {
    if (cols <= visibleCols || cursorCol == null) return 0
    val cursor = cursorCol.coerceIn(0, cols - 1)
    return if (cursor < visibleCols) 0 else cursor - visibleCols + 1
}
