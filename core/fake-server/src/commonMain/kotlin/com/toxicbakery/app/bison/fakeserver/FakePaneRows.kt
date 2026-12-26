package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.protocol.CellData
import kotlin.math.max
import kotlin.math.min

/** One line of text that a simulated program wrote to a pane. A long line wraps at the pane width. */
internal data class StyledLine(
    val text: String,
    val fg: UInt,
    val bold: Boolean = false,
    val predicted: Boolean = false,
) {
    /** Returns one cell for each character of [text], with the color and the modifiers of this line. */
    fun toCells(): List<CellData> {
        var modifier = 0
        if (bold) modifier = modifier or CellData.MOD_BOLD.toInt()
        if (predicted) modifier = modifier or CellData.MOD_PREDICTED_ECHO.toInt()
        return text.map { ch ->
            CellData(symbol = CellData.symbolForChar(ch), fg = fg, modifier = modifier.toUShort())
        }
    }
}

/**
 * The rows of one pane that are in view, and the cursor of the pane.
 *
 * [cursorCol] and [cursorRow] are relative to the top left cell of the pane. [rowsAbove] is the number of rows
 * that are above the view.
 */
internal data class PaneRows(
    val rows: List<List<CellData>>,
    val cursorCol: Int,
    val cursorRow: Int,
    val rowsAbove: Int,
)

/** Returns true when this cell shows no character. */
private fun CellData.isBlank(): Boolean = symbol.isEmpty() || symbol == " "

/** Returns true when this cell is a blank that has no style: no background color and no modifier. */
private fun CellData.isPlainBlank(): Boolean = isBlank() && bg == CellData.DEFAULT_COLOR && modifier == 0u.toUShort()

/**
 * Returns true when [cells] are a horizontal rule, for example `──────`. A rule has a minimum of 8 characters
 * that are not blank, and a minimum of three quarters of them are line characters.
 */
internal fun isHorizontalRule(cells: List<CellData>): Boolean {
    var textCount = 0
    var ruleCount = 0
    for (cell in cells) {
        if (cell.isBlank()) continue
        textCount++
        val code = cell.symbol[0].code
        val isRuleChar = code in 0x2500..0x2509 ||
            code == 0x254C ||
            code == 0x254D ||
            code == 0x2550 ||
            code == '-'.code ||
            code == '='.code
        if (isRuleChar) ruleCount++
    }
    return textCount >= 8 && ruleCount * 4 >= textCount * 3
}

/**
 * Divides the [lines] of a pane into rows of a maximum of [width] cells, and keeps the last [height] rows.
 *
 * This function uses the same rules as `renderAnsiIntoRect` of `RealHerdrSshClient`. Thus the simulated server and a
 * real Herdr server give the same rows for the same text and the same pane size:
 * - The blanks with no style at the end of a line are not part of the line.
 * - A line that is longer than [width] continues on the next row.
 * - A horizontal rule that is longer than [width] stays on one row. The row has only the first [width] cells.
 * - When the pane has more than [height] rows, the empty rows at the end go first. Then the last [height] rows stay.
 * - The rows start at the top of the pane.
 * - The cursor is after the last text of the last row with text, and after the blanks at the end of that row.
 *   The cursor stays in the pane. With no text, the cursor is in the second column of the first row, as in the
 *   real client.
 */
internal fun layoutPaneRows(lines: List<List<CellData>>, width: Int, height: Int): PaneRows {
    val usableWidth = width.coerceAtLeast(1)
    val usableHeight = height.coerceAtLeast(1)

    val wrapped = ArrayList<List<CellData>>(lines.size + 16)
    // For each row of `wrapped`, the number of blanks with no style that the trim removed from its end.
    val trimmedBlanks = ArrayList<Int>(lines.size + 16)

    for (line in lines) {
        val textSize = line.size - line.asReversed().takeWhile { it.isPlainBlank() }.size
        val trimmed = line.size - textSize
        val cells = line.subList(0, textSize)
        when {
            cells.size <= usableWidth -> {
                wrapped.add(cells)
                trimmedBlanks.add(trimmed)
            }

            isHorizontalRule(cells) -> {
                wrapped.add(cells.subList(0, usableWidth))
                trimmedBlanks.add(0)
            }

            else -> {
                var offset = 0
                while (offset < cells.size) {
                    val end = min(cells.size, offset + usableWidth)
                    wrapped.add(cells.subList(offset, end))
                    // Only the last row of the line has the trimmed blanks at its end.
                    trimmedBlanks.add(if (end == cells.size) trimmed else 0)
                    offset = end
                }
            }
        }
    }

    while (wrapped.size > usableHeight && wrapped.last().isEmpty()) {
        wrapped.removeAt(wrapped.lastIndex)
        trimmedBlanks.removeAt(trimmedBlanks.lastIndex)
    }
    val rowsAbove = max(0, wrapped.size - usableHeight)
    val visible = wrapped.subList(rowsAbove, wrapped.size)
    val visibleTrimmed = trimmedBlanks.subList(rowsAbove, trimmedBlanks.size)

    var lastTextCol = 0
    var lastTextRow = -1
    for ((rowIndex, row) in visible.withIndex()) {
        val textCol = row.indexOfLast { !it.isBlank() }
        if (textCol >= 0) {
            lastTextCol = textCol
            lastTextRow = rowIndex
        }
    }
    val afterText = lastTextCol + 1
    val afterBlanks = if (lastTextRow >= 0) visible[lastTextRow].size + visibleTrimmed[lastTextRow] else afterText

    return PaneRows(
        rows = visible.toList(),
        cursorCol = min(usableWidth - 1, max(afterText, afterBlanks)),
        cursorRow = max(0, lastTextRow),
        rowsAbove = rowsAbove,
    )
}
