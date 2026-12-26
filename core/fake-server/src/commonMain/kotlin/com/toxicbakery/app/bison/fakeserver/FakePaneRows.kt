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
    /**
     * Returns the cells of [text], with the color and the modifiers of this line. The cell rules are those of
     * `renderAnsiIntoRect` of `RealHerdrSshClient`:
     * - Each Unicode code point gives one cell. Thus a surrogate pair gives one cell.
     * - A tab gives blanks with no style to the next tab stop. The tab stops are four cells apart.
     * - A control character gives no cell.
     * - A zero-width character gives no cell ([isZeroWidth]).
     * - A line has a maximum of [MAX_LINE_CELLS] cells.
     *
     * These rules of the real client are not here, because the text of the simulated server does not use them:
     * - The real client reads escape sequences (colors and cursor moves). Here, the escape character gives no
     *   cell, and the other characters of the sequence are text.
     * - In the real client, a carriage return and a backspace move the write position. Here, they give no cell.
     * - The real client finds the category of each code point. Here, a code point above U+FFFF has no category.
     */
    fun toCells(): List<CellData> {
        var modifierBits = 0
        if (bold) modifierBits = modifierBits or CellData.MOD_BOLD.toInt()
        if (predicted) modifierBits = modifierBits or CellData.MOD_PREDICTED_ECHO.toInt()
        val modifier = modifierBits.toUShort()

        val cells = ArrayList<CellData>(min(text.length, MAX_LINE_CELLS))
        var index = 0
        while (index < text.length && cells.size < MAX_LINE_CELLS) {
            val ch = text[index]
            val low = text.getOrNull(index + 1)
            val codePoint = if (ch.isHighSurrogate() && low != null && low.isLowSurrogate()) {
                0x10000 + ((ch.code - 0xD800) shl 10) + (low.code - 0xDC00)
            } else {
                ch.code
            }
            index += if (codePoint > 0xFFFF) 2 else 1
            when {
                ch == '\t' -> {
                    val nextStop = min((cells.size / TAB_STOP + 1) * TAB_STOP, MAX_LINE_CELLS)
                    while (cells.size < nextStop) cells.add(CellData.EMPTY)
                }

                codePoint < 0x20 || codePoint == 0x7F || isZeroWidth(codePoint) -> Unit

                else -> cells.add(
                    CellData(symbol = CellData.symbolForCodepoint(codePoint), fg = fg, modifier = modifier),
                )
            }
        }
        return cells
    }

    companion object {
        /** The maximum number of cells of one line, as in the real client. */
        const val MAX_LINE_CELLS: Int = 512

        private const val TAB_STOP = 4
    }
}

/**
 * Returns true when [codePoint] has no width: a variation selector (U+FE00 to U+FE0F), a zero-width space or
 * joiner (U+200B to U+200D), or a character of the categories non-spacing mark, enclosing mark, or format. The
 * category rule applies only to a code point of a maximum of U+FFFF.
 */
internal fun isZeroWidth(codePoint: Int): Boolean {
    if (codePoint in 0xFE00..0xFE0F || codePoint in 0x200B..0x200D) return true
    if (codePoint > 0xFFFF) return false
    return when (codePoint.toChar().category) {
        CharCategory.NON_SPACING_MARK, CharCategory.ENCLOSING_MARK, CharCategory.FORMAT -> true
        else -> false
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
 * This function uses the row rules of `renderAnsiIntoRect` of `RealHerdrSshClient`. The cells of each line come
 * from [StyledLine.toCells], which gives the cell rules and their limits. The real client can also move the
 * cursor back after an erase (`eraseSize`). The simulated server does not use that rule.
 *
 * The row rules are:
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
