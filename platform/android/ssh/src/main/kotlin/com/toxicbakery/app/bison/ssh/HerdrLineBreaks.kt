package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.protocol.CellData

/**
 * The columns of a pane that Herdr can use for its borders and its scrollbar. The layout gives the size with these
 * columns, and the shell in the pane gets the size without them. In Herdr 0.9.5, a pane that is alone in its tab has 1
 * such column, and a pane next to other panes has 3.
 */
private const val MAX_FRAME_COLS = 3

/**
 * Returns the indexes of the [lines] of a pane that continue on the next line, because Herdr broke one long line at the
 * width of the pane, for example a long URL.
 *
 * The `pane.read` answer does not mark these breaks. This function looks for a line that is as wide as the pane
 * ([layoutCols] in the layout) and that is one of the widest lines, with text in its last cell and text in the first
 * cell of the next line. The blanks at the end of each line are not in [lines]. A line that Herdr broke at a blank is
 * thus not in the result. A line of box characters or of one repeated character is a rule and not text.
 */
internal fun herdrContinuedLines(lines: List<List<CellData>>, layoutCols: Int): Set<Int> {
    val widest = lines.maxOfOrNull { it.size } ?: return emptySet()
    if (widest < layoutCols - MAX_FRAME_COLS || widest <= 1) return emptySet()
    return (0 until lines.lastIndex).filterTo(mutableSetOf()) { index ->
        val line = lines[index]
        line.size == widest &&
            line.last().isText() &&
            lines[index + 1].firstOrNull()?.isText() == true &&
            line.any { it.symbol != line.first().symbol }
    }
}

private fun CellData.isText(): Boolean = symbol.isNotBlank() && symbol[0].code !in 0x2500..0x259F
