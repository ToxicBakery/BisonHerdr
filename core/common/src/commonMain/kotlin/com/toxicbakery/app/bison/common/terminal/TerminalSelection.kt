package com.toxicbakery.app.bison.common.terminal

import androidx.compose.runtime.Immutable
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.SurfaceRect

/**
 * A text selection in one terminal pane, in cells of the frame grid. The two ends are in the selection.
 *
 * The selection follows the reading order. It starts at the cell ([startCol], [startRow]) and goes to the right edge
 * of the pane. It contains the full width of the pane for each row between the two ends, and it stops at the cell
 * ([endCol], [endRow]). [TerminalSelectionDrag] and the functions of this file put the start before the end.
 */
@Immutable
data class TerminalSelectionRange(
    val paneId: String,
    val startCol: Int,
    val startRow: Int,
    val endCol: Int,
    val endRow: Int,
)

/** The selected cells of one row, from [firstCol] to [lastCol]. The two columns are in the selection. */
internal data class TerminalSelectionRow(
    val row: Int,
    val firstCol: Int,
    val lastCol: Int,
)

/** The cells that a pane uses in the frame grid. The right column and the bottom row are in the pane. */
internal data class TerminalPaneCells(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    /** Returns [cell], or the nearest cell of the pane when [cell] is not in the pane. */
    fun nearest(cell: TerminalGridCell): TerminalGridCell = TerminalGridCell(
        col = cell.col.coerceIn(left, right),
        row = cell.row.coerceIn(top, bottom),
    )
}

/** Compares two cells in the reading order: the row first, and then the column. */
internal val ReadingOrder: Comparator<TerminalGridCell> = compareBy({ it.row }, { it.col })

/** Returns the cells of [pane] in the grid of [frame], or null when no cell of the pane is in the grid. */
internal fun paneCells(frame: FrameData, pane: PaneSurfacePane): TerminalPaneCells? {
    val rect: SurfaceRect = pane.innerRect
    val left = rect.x.toInt()
    val top = rect.y.toInt()
    val right = minOf(left + rect.width.toInt(), frame.width.toInt()) - 1
    val bottom = minOf(top + rect.height.toInt(), frame.height.toInt()) - 1
    return if (right < left || bottom < top) null else TerminalPaneCells(left, top, right, bottom)
}

/** Returns the cells of the pane [paneId], or null when this frame does not show the pane. */
internal fun PaneSurfaceFrame.cellsOfPane(paneId: String): TerminalPaneCells? =
    panes.firstOrNull { it.paneId == paneId }?.let { paneCells(frame, it) }

/**
 * Returns the selected cells of each row of [range], from the top to the bottom.
 *
 * The highlight and [selectedText] both use this function. Thus the copied text is always the text below the
 * highlight. The list is empty when the frame does not show the pane.
 */
internal fun PaneSurfaceFrame.selectionRows(range: TerminalSelectionRange): List<TerminalSelectionRow> {
    val cells = cellsOfPane(range.paneId) ?: return emptyList()
    val start = cells.nearest(TerminalGridCell(col = range.startCol, row = range.startRow))
    val end = cells.nearest(TerminalGridCell(col = range.endCol, row = range.endRow))
    return (start.row..end.row).mapNotNull { row ->
        val firstCol = if (row == start.row) start.col else cells.left
        val lastCol = if (row == end.row) end.col else cells.right
        if (lastCol < firstCol) null else TerminalSelectionRow(row, firstCol, lastCol)
    }
}

/**
 * Returns the text of [range] as the terminal shows it.
 *
 * The blanks at the end of a row are padding of the grid, so they are not in the text. When a line continues on the next
 * row ([PaneSurfacePane.continuedRows]), for example a long URL, this function puts no line break between the two rows,
 * and it keeps the blanks of the line.
 */
internal fun PaneSurfaceFrame.selectedText(range: TerminalSelectionRange): String {
    val continuedRows = panes.firstOrNull { it.paneId == range.paneId }?.continuedRows.orEmpty()
    val rows = selectionRows(range)
    return buildString {
        rows.forEachIndexed { index, row ->
            val lineEnd = continuedRows[row.row]
            if (index < rows.lastIndex && lineEnd != null) {
                append(rowText(row.copy(lastCol = minOf(row.lastCol, lineEnd - 1))))
            } else {
                append(rowText(row).trimEnd(' ')).append('\n')
            }
        }
    }.trimEnd('\n')
}

private fun PaneSurfaceFrame.rowText(row: TerminalSelectionRow): String = buildString {
    for (col in row.firstCol..row.lastCol) {
        val cell = frame.cellAt(col, row.row)
        when {
            cell == null -> append(' ')
            // The second cell of a wide character has no text of its own.
            cell.skip -> Unit
            else -> append(cell.symbol.ifEmpty { " " })
        }
    }
}

/** Returns the text of [cell]. The second cell of a wide character gives the text of the first cell. */
private fun PaneSurfaceFrame.symbolAt(cell: TerminalGridCell): String {
    val data = frame.cellAt(cell.col, cell.row) ?: return ""
    if (!data.skip) return data.symbol
    return frame.cellAt(cell.col - 1, cell.row)?.symbol.orEmpty()
}

private fun isBoxOrBlock(symbol: String): Boolean = symbol.firstOrNull()?.code in 0x2500..0x259F

/**
 * The characters that are not in a word. A path, a URL, an option such as `--no-daemon`, and an assignment have none of
 * these characters, so a long press selects each of them completely.
 */
private const val WORD_DELIMITERS = "\"'`()[]{}<>|;,"

/** The characters that are not in a word when they are after its last letter, for example the period of a sentence. */
private const val WORD_END_PUNCTUATION = ".:!?"

private fun isWordSymbol(symbol: String): Boolean =
    symbol.isNotBlank() && !isBoxOrBlock(symbol) && symbol.none { it in WORD_DELIMITERS }

/**
 * Returns the word at [cell] in [pane], or null when the grid does not show the pane. A word can go across rows when its
 * line continues on the next row, for example a long URL. On a cell with no word, for example a blank cell, the range
 * contains only that cell. The user can then move the ends, or paste.
 */
internal fun PaneSurfaceFrame.wordAt(pane: PaneSurfacePane, cell: TerminalGridCell): TerminalSelectionRange? {
    val cells = paneCells(frame, pane) ?: return null
    val pressed = cells.nearest(cell)

    // The cells before and after a cell in its line, or null at the end of the line.
    fun previous(of: TerminalGridCell): TerminalGridCell? {
        if (of.col > cells.left) return of.copy(col = of.col - 1)
        val lineEnd = pane.continuedRows[of.row - 1]?.takeIf { of.row > cells.top } ?: return null
        return TerminalGridCell(col = (lineEnd - 1).coerceIn(cells.left, cells.right), row = of.row - 1)
    }

    fun next(of: TerminalGridCell): TerminalGridCell? {
        val lineEnd = pane.continuedRows[of.row]?.takeIf { of.row < cells.bottom }
        return when {
            lineEnd != null && of.col >= lineEnd - 1 -> TerminalGridCell(col = cells.left, row = of.row + 1)
            of.col < cells.right -> of.copy(col = of.col + 1)
            else -> null
        }
    }

    fun isWord(at: TerminalGridCell): Boolean = isWordSymbol(symbolAt(at))
    var first = pressed
    var last = pressed
    if (isWord(pressed)) {
        while (true) first = previous(first)?.takeIf(::isWord) ?: break
        while (true) last = next(last)?.takeIf(::isWord) ?: break
        while (last != pressed && symbolAt(last) in WORD_END_PUNCTUATION) last = previous(last) ?: break
    }
    return TerminalSelectionRange(
        paneId = pane.paneId,
        startCol = first.col,
        startRow = first.row,
        endCol = last.col,
        endRow = last.row,
    )
}

/** Returns the range of all text that the pane [paneId] shows, or null when it shows no text. */
internal fun PaneSurfaceFrame.allTextOf(paneId: String): TerminalSelectionRange? {
    val cells = cellsOfPane(paneId) ?: return null
    fun hasText(row: Int): Boolean = rowText(TerminalSelectionRow(row, cells.left, cells.right)).isNotBlank()
    val firstRow = (cells.top..cells.bottom).firstOrNull(::hasText) ?: return null
    val lastRow = (cells.top..cells.bottom).last(::hasText)
    return TerminalSelectionRange(
        paneId = paneId,
        startCol = cells.left,
        startRow = firstRow,
        endCol = cells.right,
        endRow = lastRow,
    )
}

/**
 * One drag that changes a selection. The selection always contains the anchor, and it goes from the anchor to the cell
 * below the pointer. The anchor is the word of a long press, the first cell of a mouse drag, or the end that does not
 * move when the user drags a handle.
 */
internal class TerminalSelectionDrag(private val anchor: TerminalSelectionRange) {

    /** Returns the selection from the anchor to [cell]. A [cell] out of the pane gives the nearest cell of the pane. */
    fun rangeTo(cell: TerminalGridCell, cells: TerminalPaneCells): TerminalSelectionRange {
        val target = cells.nearest(cell)
        val start = minOf(TerminalGridCell(col = anchor.startCol, row = anchor.startRow), target, ReadingOrder)
        val end = maxOf(TerminalGridCell(col = anchor.endCol, row = anchor.endRow), target, ReadingOrder)
        return TerminalSelectionRange(
            paneId = anchor.paneId,
            startCol = start.col,
            startRow = start.row,
            endCol = end.col,
            endRow = end.row,
        )
    }
}
