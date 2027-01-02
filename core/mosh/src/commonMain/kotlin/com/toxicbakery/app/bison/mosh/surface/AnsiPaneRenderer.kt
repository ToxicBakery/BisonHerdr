package com.toxicbakery.app.bison.mosh.surface

import com.toxicbakery.app.bison.mosh.term.CellWidth
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.SurfaceRect

/**
 * Pure KMP ANSI renderer for fallback `pane.read` panes inside [MoshSurfaceComposer].
 *
 * Renders ANSI SGR and basic cursor sequences into one [SurfaceRect] of a row-backed cell grid, wraps lines to the
 * rectangle width, clamps horizontal dividers to one row, and returns the guessed cursor and wrapped rows.
 */
internal object AnsiPaneRenderer {

    internal data class RenderedAnsiPane(
        val cursorCol: Int,
        val cursorRow: Int,
        val continuedRows: Map<Int, Int>,
    )

    private data class SgrState(
        val fg: UInt,
        val bg: UInt,
        val mod: UShort,
    )

    private val RESET_SGR = SgrState(CellData.DEFAULT_COLOR, CellData.DEFAULT_COLOR, 0u)

    fun render(
        ansiText: String,
        rect: SurfaceRect,
        layoutCols: Int,
        gridRows: Array<Array<CellData>>,
        gridCols: Int,
        gridHeight: Int,
    ): RenderedAnsiPane {
        val startX = rect.x.toInt().coerceIn(0, (gridCols - 1).coerceAtLeast(0))
        val startY = rect.y.toInt().coerceIn(0, (gridHeight - 1).coerceAtLeast(0))
        val maxW = rect.width.toInt().coerceAtLeast(1)
        val maxH = rect.height.toInt().coerceAtLeast(1)
        val endX = minOf(gridCols, startX + maxW)
        val endY = minOf(gridHeight, startY + maxH)
        val usableW = (endX - startX).coerceAtLeast(1)
        val usableH = (endY - startY).coerceAtLeast(1)

        val rawLines = ansiText.replace("\r\n", "\n").split('\n')

        var fg = CellData.DEFAULT_COLOR
        var bg = CellData.DEFAULT_COLOR
        var mod: UShort = 0u

        val wrappedRows = ArrayList<List<CellData>>(rawLines.size + 16)
        val trimmedBlanks = ArrayList<Int>(rawLines.size + 16)
        val lines = ArrayList<List<CellData>>(rawLines.size)
        val lastRowOfLine = ArrayList<Int>(rawLines.size)
        val continuedRowIndexes = HashSet<Int>()

        for (line in rawLines) {
            val lineCells = ArrayList<CellData>(minOf(line.length.coerceAtLeast(16), 256))
            var col = 0
            var i = 0

            fun ensureCol(targetCol: Int) {
                while (lineCells.size < targetCol && lineCells.size < MAX_LINE_COLS) {
                    lineCells.add(CellData.EMPTY)
                }
            }

            while (i < line.length) {
                val ch = line[i]
                if (ch == '\u001b') {
                    if (i + 1 < line.length && line[i + 1] == '[') {
                        var j = i + 2
                        while (j < line.length && line[j].code !in 0x40..0x7E) j++
                        if (j < line.length) {
                            val finalChar = line[j]
                            val paramsStr = line.substring(i + 2, j)
                            when (finalChar) {
                                'm' -> {
                                    val sgr = applySgr(paramsStr, fg, bg, mod)
                                    fg = sgr.fg
                                    bg = sgr.bg
                                    mod = sgr.mod
                                }
                                'C' -> {
                                    val count = paramsStr.toIntOrNull()?.coerceAtLeast(1) ?: 1
                                    col = (col + count).coerceAtMost(MAX_LINE_COLS)
                                    ensureCol(col)
                                }
                                'D' -> {
                                    val count = paramsStr.toIntOrNull()?.coerceAtLeast(1) ?: 1
                                    col = (col - count).coerceAtLeast(0)
                                }
                                'G' -> {
                                    val target = paramsStr.toIntOrNull()?.coerceAtLeast(1) ?: 1
                                    col = (target - 1).coerceIn(0, MAX_LINE_COLS)
                                    ensureCol(col)
                                }
                                'K' -> {
                                    val mode = paramsStr.toIntOrNull() ?: 0
                                    if (mode == 0 && col < lineCells.size) {
                                        while (lineCells.size > col) lineCells.removeAt(lineCells.lastIndex)
                                    } else if (mode == 2) {
                                        lineCells.clear()
                                    }
                                }
                            }
                            i = j + 1
                            continue
                        }
                    } else if (i + 1 < line.length && line[i + 1] == ']') {
                        var j = i + 2
                        while (j < line.length && line[j] != '\u0007') {
                            if (line[j] == '\u001b' && j + 1 < line.length && line[j + 1] == '\\') {
                                j++
                                break
                            }
                            j++
                        }
                        i = (j + 1).coerceAtMost(line.length)
                        continue
                    }
                    i++
                    continue
                }

                when (ch) {
                    '\r' -> {
                        col = 0
                        i++
                        continue
                    }
                    '\t' -> {
                        col = (((col / TAB_STOP) + 1) * TAB_STOP).coerceAtMost(MAX_LINE_COLS)
                        ensureCol(col)
                        i++
                        continue
                    }
                    '\b' -> {
                        col = (col - 1).coerceAtLeast(0)
                        i++
                        continue
                    }
                }

                val codePoint = decodeCodePoint(line, i)
                val charCount = if (codePoint > 0xFFFF) 2 else 1
                if (codePoint < 0x20 || codePoint == 0x7F) {
                    i += charCount
                    continue
                }
                if (CellWidth.of(codePoint) == 0 || codePoint in 0xFE00..0xFE0F || codePoint == 0x200C) {
                    i += charCount
                    continue
                }

                if (col < MAX_LINE_COLS) {
                    ensureCol(col)
                    val cell = CellData(
                        symbol = CellData.symbolForCodepoint(codePoint),
                        fg = fg,
                        bg = bg,
                        modifier = mod,
                    )
                    if (col < lineCells.size) {
                        lineCells[col] = cell
                    } else {
                        lineCells.add(cell)
                    }
                    col++
                }
                i += charCount
            }

            var trimmed = 0
            while (lineCells.isNotEmpty()) {
                val tail = lineCells.last()
                if ((tail.symbol.isEmpty() || tail.symbol == " ") &&
                    tail.bg == CellData.DEFAULT_COLOR &&
                    tail.modifier == 0u.toUShort()
                ) {
                    lineCells.removeAt(lineCells.lastIndex)
                    trimmed++
                } else {
                    break
                }
            }

            if (lineCells.size <= usableW) {
                wrappedRows.add(lineCells)
                trimmedBlanks.add(trimmed)
            } else if (isHorizontalDivider(lineCells)) {
                wrappedRows.add(lineCells.subList(0, usableW))
                trimmedBlanks.add(0)
            } else {
                var offset = 0
                while (offset < lineCells.size) {
                    val end = minOf(lineCells.size, offset + usableW)
                    wrappedRows.add(lineCells.subList(offset, end))
                    trimmedBlanks.add(if (end == lineCells.size) trimmed else 0)
                    if (end < lineCells.size) continuedRowIndexes.add(wrappedRows.lastIndex)
                    offset = end
                }
            }
            lines.add(lineCells)
            lastRowOfLine.add(wrappedRows.lastIndex)
        }

        if (layoutCols > 0) {
            for (index in 0 until lines.lastIndex) {
                if (lines[index].size == layoutCols && lines[index + 1].isNotEmpty()) {
                    continuedRowIndexes.add(lastRowOfLine[index])
                }
            }
        }

        while (wrappedRows.size > usableH && wrappedRows.last().isEmpty()) {
            wrappedRows.removeAt(wrappedRows.lastIndex)
            trimmedBlanks.removeAt(trimmedBlanks.lastIndex)
        }
        val visibleRows = if (wrappedRows.size > usableH) wrappedRows.takeLast(usableH) else wrappedRows
        val visibleTrimmedBlanks = trimmedBlanks.takeLast(visibleRows.size)

        var lastCol = startX
        var lastRow = startY
        var lastRowIndex = -1

        for (rowIdx in visibleRows.indices) {
            val row = startY + rowIdx
            if (row >= endY) break
            val destRow = gridRows[row]
            val rowCells = visibleRows[rowIdx]
            for (colIdx in rowCells.indices) {
                val col = startX + colIdx
                if (col >= endX) break
                val cell = rowCells[colIdx]
                destRow[col] = cell
                if (cell.symbol.isNotEmpty() && cell.symbol != " ") {
                    lastCol = col
                    lastRow = row
                    lastRowIndex = rowIdx
                }
            }
        }

        val afterText = lastCol + 1
        val afterBlanks = if (lastRowIndex >= 0) {
            startX + visibleRows[lastRowIndex].size + visibleTrimmedBlanks[lastRowIndex]
        } else {
            afterText
        }
        val cursorCol = minOf(endX - 1, maxOf(afterText, afterBlanks))
        val firstVisibleIndex = wrappedRows.size - visibleRows.size
        val continuedRows = continuedRowIndexes
            .filter { idx -> idx >= firstVisibleIndex && idx < wrappedRows.lastIndex }
            .associate { idx -> (startY + idx - firstVisibleIndex) to (startX + wrappedRows[idx].size) }

        return RenderedAnsiPane(
            cursorCol = cursorCol.coerceAtLeast(startX),
            cursorRow = lastRow,
            continuedRows = continuedRows,
        )
    }

    private fun isHorizontalDivider(cells: List<CellData>): Boolean {
        var nonSpaceCount = 0
        var hLineCount = 0
        for (cell in cells) {
            val symbol = cell.symbol
            if (symbol.isNotEmpty() && symbol != " ") {
                nonSpaceCount++
                val code = symbol[0].code
                if (code in 0x2500..0x2509 ||
                    code == 0x254C ||
                    code == 0x254D ||
                    code == 0x2550 ||
                    code == '-'.code ||
                    code == '='.code
                ) {
                    hLineCount++
                }
            }
        }
        return nonSpaceCount >= 8 && hLineCount * 4 >= nonSpaceCount * 3
    }

    private fun decodeCodePoint(text: String, index: Int): Int {
        val high = text[index]
        if (high in '\uD800'..'\uDBFF' && index + 1 < text.length) {
            val low = text[index + 1]
            if (low in '\uDC00'..'\uDFFF') {
                return 0x10000 + ((high.code - 0xD800) shl 10) + (low.code - 0xDC00)
            }
        }
        return high.code
    }

    private fun applySgr(paramsStr: String, currentFg: UInt, currentBg: UInt, currentMod: UShort): SgrState {
        if (paramsStr.isEmpty()) return RESET_SGR
        val rawTokens = paramsStr.split(';')
        var fg = currentFg
        var bg = currentBg
        var mod = currentMod.toInt()
        var idx = 0
        while (idx < rawTokens.size) {
            val token = rawTokens[idx]
            if (token.contains(':')) {
                val sub = token.split(':')
                if (sub.firstOrNull()?.toIntOrNull() == 4) {
                    when (sub.getOrNull(1)?.toIntOrNull() ?: 1) {
                        0 -> mod = mod and (CellData.MOD_UNDERLINE.toInt() or CellData.MOD_CURLY_UNDERLINE.toInt()).inv()
                        3 -> mod = mod or CellData.MOD_CURLY_UNDERLINE.toInt()
                        else -> mod = mod or CellData.MOD_UNDERLINE.toInt()
                    }
                }
                idx++
                continue
            }
            when (val code = if (token.isEmpty()) 0 else (token.toIntOrNull() ?: -1)) {
                0 -> {
                    fg = CellData.DEFAULT_COLOR
                    bg = CellData.DEFAULT_COLOR
                    mod = 0
                }
                1 -> mod = mod or CellData.MOD_BOLD.toInt()
                2 -> mod = mod or CellData.MOD_DIM.toInt()
                3 -> mod = mod or CellData.MOD_ITALIC.toInt()
                4 -> mod = mod or CellData.MOD_UNDERLINE.toInt()
                7 -> mod = mod or CellData.MOD_REVERSE.toInt()
                9 -> mod = mod or CellData.MOD_STRIKETHROUGH.toInt()
                22 -> mod = mod and (CellData.MOD_BOLD.toInt() or CellData.MOD_DIM.toInt()).inv()
                23 -> mod = mod and CellData.MOD_ITALIC.toInt().inv()
                24 -> mod = mod and (CellData.MOD_UNDERLINE.toInt() or CellData.MOD_CURLY_UNDERLINE.toInt()).inv()
                27 -> mod = mod and CellData.MOD_REVERSE.toInt().inv()
                29 -> mod = mod and CellData.MOD_STRIKETHROUGH.toInt().inv()
                in 30..37 -> fg = CellData.indexedColor(code - 30)
                39 -> fg = CellData.DEFAULT_COLOR
                in 40..47 -> bg = CellData.indexedColor(code - 40)
                49 -> bg = CellData.DEFAULT_COLOR
                in 90..97 -> fg = CellData.indexedColor(code - 90 + 8)
                in 100..107 -> bg = CellData.indexedColor(code - 100 + 8)
                38 -> {
                    val mode = rawTokens.getOrNull(idx + 1)?.toIntOrNull()
                    if (mode == 5 && idx + 2 < rawTokens.size) {
                        fg = CellData.indexedColor((rawTokens[idx + 2].toIntOrNull() ?: 0).coerceIn(0, 255))
                        idx += 2
                    } else if (mode == 2 && idx + 4 < rawTokens.size) {
                        fg = CellData.rgbColor(
                            r = rawTokens[idx + 2].toIntOrNull() ?: 0,
                            g = rawTokens[idx + 3].toIntOrNull() ?: 0,
                            b = rawTokens[idx + 4].toIntOrNull() ?: 0,
                        )
                        idx += 4
                    }
                }
                48 -> {
                    val mode = rawTokens.getOrNull(idx + 1)?.toIntOrNull()
                    if (mode == 5 && idx + 2 < rawTokens.size) {
                        bg = CellData.indexedColor((rawTokens[idx + 2].toIntOrNull() ?: 0).coerceIn(0, 255))
                        idx += 2
                    } else if (mode == 2 && idx + 4 < rawTokens.size) {
                        bg = CellData.rgbColor(
                            r = rawTokens[idx + 2].toIntOrNull() ?: 0,
                            g = rawTokens[idx + 3].toIntOrNull() ?: 0,
                            b = rawTokens[idx + 4].toIntOrNull() ?: 0,
                        )
                        idx += 4
                    }
                }
                58 -> {
                    val mode = rawTokens.getOrNull(idx + 1)?.toIntOrNull()
                    if (mode == 5 && idx + 2 < rawTokens.size) {
                        idx += 2
                    } else if (mode == 2 && idx + 4 < rawTokens.size) {
                        idx += 4
                    }
                }
            }
            idx++
        }
        return SgrState(fg = fg, bg = bg, mod = mod.toUShort())
    }

    private const val MAX_LINE_COLS = 512
    private const val TAB_STOP = 4
}
