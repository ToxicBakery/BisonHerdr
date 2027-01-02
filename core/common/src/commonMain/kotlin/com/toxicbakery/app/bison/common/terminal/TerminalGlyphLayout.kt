package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.math.max
import kotlin.math.min

private val BASE_VISIBLE_BLANK_MOD_MASK: Int =
    CellData.MOD_REVERSE.toInt() or
        CellData.MOD_UNDERLINE.toInt() or
        CellData.MOD_CURLY_UNDERLINE.toInt() or
        CellData.MOD_STRIKETHROUGH.toInt()

private val ECHO_VISIBLE_BLANK_MOD_MASK: Int =
    BASE_VISIBLE_BLANK_MOD_MASK or CellData.MOD_PREDICTED_ECHO.toInt()

/**
 * Returns true when the visible slice `[firstCol, rowEndCol)` of one terminal row has no visible
 * cells.
 */
internal fun isTerminalRowBlank(
    cells: List<CellData>,
    rowBase: Int,
    firstCol: Int,
    rowEndCol: Int,
    predictiveEchoUnderlines: Boolean,
): Boolean {
    val visibleBlankMask = if (predictiveEchoUnderlines) {
        ECHO_VISIBLE_BLANK_MOD_MASK
    } else {
        BASE_VISIBLE_BLANK_MOD_MASK
    }
    for (col in firstCol until rowEndCol) {
        val cell = cells[rowBase + col]
        if (cell.skip) continue
        val symbol = cell.symbol
        val symLen = symbol.length
        val isSpace = symLen == 0 || (symLen == 1 && symbol[0].code == 0x20)
        if (!isSpace || cell.bg != CellData.DEFAULT_COLOR || (cell.modifier.toInt() and visibleBlankMask) != 0) {
            return false
        }
    }
    return true
}

/**
 * Geometry layout for fixed-width terminal glyph placement across printable ASCII (`0x21..0x7E`).
 *
 * Each glyph gets an explicit `(x, y)` coordinate from `colOffset * cellWidthPx` so column drift
 * never accumulates across wide grids or fractional cell scales.
 */
internal class TerminalGlyphLayout(
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    val ascentPx: Float,
    val descentPx: Float,
) {
    val baselineInCellPx: Float = baselineInCell(cellHeightPx, ascentPx, descentPx)

    /** Returns the horizontal offset that centers a glyph of width [glyphAdvancePx] inside one cell. */
    fun centeredOffsetX(glyphAdvancePx: Float): Float = max(0f, (cellWidthPx - glyphAdvancePx) * 0.5f)

    /** Returns the exact X coordinate for a glyph at [colOffset] from [originX]. */
    fun glyphX(originX: Float, colOffset: Int, glyphOffsetX: Float): Float =
        originX + colOffset * cellWidthPx + glyphOffsetX

    /** Returns the exact baseline Y coordinate for a row at [originY]. */
    fun glyphY(originY: Float): Float = originY + baselineInCellPx

    /** Appends one positioned glyph into [batch] at its next free slot. */
    fun appendGlyph(
        batch: GlyphRunBatch,
        glyphId: Int,
        originX: Float,
        originY: Float,
        colOffset: Int,
        glyphOffsetX: Float,
    ) {
        val idx = batch.reserveSlot()
        batch.glyphIds[idx] = glyphId
        val posBase = idx * 2
        batch.positions[posBase] = originX + colOffset * cellWidthPx + glyphOffsetX
        batch.positions[posBase + 1] = originY + baselineInCellPx
    }

    companion object {
        const val FIRST_ASCII: Int = 0x21
        const val LAST_ASCII: Int = 0x7E
        const val ASCII_COUNT: Int = LAST_ASCII - FIRST_ASCII + 1
        const val STYLE_COUNT: Int = 4

        val ASCII_STRINGS: Array<String> = Array(ASCII_COUNT) { (FIRST_ASCII + it).toChar().toString() }

        fun styleIndex(isBold: Boolean, isItalic: Boolean): Int =
            (if (isBold) 1 else 0) or (if (isItalic) 2 else 0)

        /** Computes the vertical baseline offset that centers a glyph box inside one cell. */
        fun baselineInCell(cellHeightPx: Float, ascentPx: Float, descentPx: Float): Float =
            (cellHeightPx - (descentPx - ascentPx)) * 0.5f - ascentPx
    }
}

/** Pre-shaped printable ASCII glyph table for one font style. */
internal class TerminalStyleGlyphTable<F : Any>(
    val layout: TerminalGlyphLayout,
    val glyphIds: IntArray,
    val glyphFonts: Array<F?>,
    val glyphOffsetsX: FloatArray,
)

/**
 * Reusable primitive-array buffer for batched glyph draws.
 *
 * The arrays grow only when a row exceeds previous capacity and perform zero allocations in steady
 * state.
 */
internal class GlyphRunBatch(initialCapacity: Int = 256) {
    var glyphIds: IntArray = IntArray(initialCapacity)
        private set
    var positions: FloatArray = FloatArray(initialCapacity * 2)
        private set
    var count: Int = 0
        private set

    fun clear() {
        count = 0
    }

    fun reserveSlot(): Int {
        val idx = count
        if (idx >= glyphIds.size) {
            val newCapacity = max(idx + 1, glyphIds.size * 2)
            glyphIds = glyphIds.copyOf(newCapacity)
            positions = positions.copyOf(newCapacity * 2)
        }
        count = idx + 1
        return idx
    }
}

/** Reusable primitive-array list of visible non-blank row indices for one frame. */
internal class TerminalRowIndexBuffer(initialCapacity: Int = 64) {
    var rows: IntArray = IntArray(initialCapacity)
        private set
    var count: Int = 0
        private set

    fun clear() {
        count = 0
    }

    fun add(row: Int) {
        val idx = count
        if (idx >= rows.size) {
            rows = rows.copyOf(max(idx + 1, rows.size * 2))
        }
        rows[idx] = row
        count = idx + 1
    }
}

/**
 * Emits all visible non-blank rows of [frame] directly in two passes.
 *
 * Pass 1 emits contiguous cell backgrounds and line decorations for every visible non-blank row.
 * Pass 2 batches consecutive printable ASCII glyphs with the same style, color, and font into
 * [glyphBatch], and emits box elements and fallback symbols in row-major order.
 *
 * Grid coordinates place cell `(col, row)` at `(col * cellWidthPx, row * cellHeightPx)`.
 */
internal inline fun <F : Any> emitBatchedTerminalFrame(
    frame: FrameData,
    firstCol: Int,
    firstRow: Int,
    endCol: Int,
    endRow: Int,
    cellWidthPx: Float,
    cellHeightPx: Float,
    lut: TerminalColorLut,
    predictiveEchoUnderlines: Boolean,
    glyphBatch: GlyphRunBatch,
    nonBlankRows: TerminalRowIndexBuffer,
    drawBackgroundRect: (xPx: Float, yPx: Float, widthPx: Float, heightPx: Float, bgArgb: Int) -> Unit,
    drawUnderline: (startX: Float, endX: Float, yPx: Float, fgArgb: Int) -> Unit,
    drawStrikethrough: (startX: Float, endX: Float, yPx: Float, fgArgb: Int) -> Unit,
    drawCurlyUnderline: (startX: Float, endX: Float, yPx: Float, colorArgb: Int) -> Unit,
    tableForStyle: (styleIdx: Int) -> TerminalStyleGlyphTable<F>,
    flushGlyphBatch: (batch: GlyphRunBatch, styleIdx: Int, fgArgb: Int, font: F) -> Unit,
    drawBoxHLine: (x1: Float, x2: Float, y: Float, stroke: Float, fgArgb: Int) -> Unit,
    drawBoxVLine: (x: Float, y1: Float, y2: Float, stroke: Float, fgArgb: Int) -> Unit,
    drawBoxRect: (left: Float, top: Float, width: Float, height: Float, fgArgb: Int, alphaOverride: Float) -> Unit,
    drawFallbackSymbol: (symbol: String, styleIdx: Int, fgArgb: Int, cellX: Float, cellY: Float) -> Unit,
) {
    val frameWidth = frame.width.toInt()
    val cells = frame.cells
    val cellsSize = cells.size
    if (frameWidth <= 0 || cellsSize == 0 || firstCol < 0 || firstRow < 0) return
    val clampedEndCol = min(endCol, frameWidth)
    val clampedEndRow = min(endRow, frame.height.toInt())
    if (clampedEndCol <= firstCol || clampedEndRow <= firstRow) return

    nonBlankRows.clear()
    for (row in firstRow until clampedEndRow) {
        val rowBase = row * frameWidth
        if (rowBase >= cellsSize) break
        val rowEndCol = min(clampedEndCol, cellsSize - rowBase)
        if (rowEndCol <= firstCol) continue
        if (!isTerminalRowBlank(cells, rowBase, firstCol, rowEndCol, predictiveEchoUnderlines)) {
            nonBlankRows.add(row)
        }
    }
    val nonBlankCount = nonBlankRows.count
    if (nonBlankCount == 0) return
    val rowIndices = nonBlankRows.rows

    // Pass 1: Emit contiguous cell backgrounds and line decorations for all visible rows.
    for (rowIdx in 0 until nonBlankCount) {
        val row = rowIndices[rowIdx]
        val rowBase = row * frameWidth
        val rowEndCol = min(clampedEndCol, cellsSize - rowBase)
        val yPx = row * cellHeightPx

        var col = firstCol
        var hasCachedColor = false
        var lastFgEnc = 0u
        var lastBgEnc = 0u
        var lastColorFlags = 0
        var lastFgArgb = lut.defaultFgArgb
        var lastBgArgb = lut.defaultBgArgb

        while (col < rowEndCol) {
            val cell = cells[rowBase + col]
            if (cell.skip) {
                col++
                continue
            }

            val cellFg = cell.fg
            val cellBg = cell.bg
            val cellMod = cell.modifier
            val modInt = cellMod.toInt()
            val colorFlags = modInt and (CellData.MOD_DIM.toInt() or CellData.MOD_REVERSE.toInt())

            val fgArgb: Int
            val bgArgb: Int
            if (hasCachedColor && cellFg == lastFgEnc && cellBg == lastBgEnc && colorFlags == lastColorFlags) {
                fgArgb = lastFgArgb
                bgArgb = lastBgArgb
            } else {
                val isDim = (colorFlags and CellData.MOD_DIM.toInt()) != 0
                val isReverse = (colorFlags and CellData.MOD_REVERSE.toInt()) != 0
                val rawFg = lut.resolveForegroundArgb(cellFg, isDim = isDim)
                val rawBg = lut.resolveBackgroundArgb(cellBg)
                fgArgb = if (isReverse) rawBg else rawFg
                bgArgb = if (isReverse) rawFg else rawBg
                hasCachedColor = true
                lastFgEnc = cellFg
                lastBgEnc = cellBg
                lastColorFlags = colorFlags
                lastFgArgb = fgArgb
                lastBgArgb = bgArgb
            }

            var runEnd = col + 1
            while (runEnd < rowEndCol) {
                val next = cells[rowBase + runEnd]
                if (next.skip || next.fg != cellFg || next.bg != cellBg || next.modifier != cellMod) break
                runEnd++
            }

            val xPx = col * cellWidthPx
            val runWidthPx = (runEnd - col) * cellWidthPx

            if (bgArgb != lut.defaultBgArgb) {
                drawBackgroundRect(xPx, yPx, runWidthPx, cellHeightPx, bgArgb)
            }

            if (cell.isUnderline || (predictiveEchoUnderlines && cell.isPredictedEcho)) {
                drawUnderline(xPx, xPx + runWidthPx, yPx, fgArgb)
            }

            if (cell.isStrikethrough) {
                drawStrikethrough(xPx, xPx + runWidthPx, yPx, fgArgb)
            }

            if (cell.isCurlyUnderline) {
                drawCurlyUnderline(xPx, xPx + runWidthPx, yPx, lut.redArgb)
            }

            col = runEnd
        }
    }

    // Pass 2: Batch printable ASCII glyphs into runs and emit box elements and fallback symbols.
    for (rowIdx in 0 until nonBlankCount) {
        val row = rowIndices[rowIdx]
        val rowBase = row * frameWidth
        val rowEndCol = min(clampedEndCol, cellsSize - rowBase)
        val yPx = row * cellHeightPx

        glyphBatch.clear()
        var activeStyleIdx = -1
        var activeFgArgb = 0
        var activeFont: F? = null

        var hasCachedFg = false
        var lastActiveEncoded = 0u
        var lastFgFlags = 0
        var lastGlyphFgArgb = lut.defaultFgArgb

        for (col in firstCol until rowEndCol) {
            val cell = cells[rowBase + col]
            if (cell.skip) continue
            val symbol = cell.symbol
            val symLen = symbol.length
            if (symLen == 0) continue
            val firstCode = symbol[0].code
            if (symLen == 1 && firstCode == 0x20) continue

            val modInt = cell.modifier.toInt()
            val isReverse = (modInt and CellData.MOD_REVERSE.toInt()) != 0
            val colorFlags = modInt and (CellData.MOD_DIM.toInt() or CellData.MOD_REVERSE.toInt())
            val activeEncoded = if (isReverse) cell.bg else cell.fg

            val fgArgb = if (hasCachedFg && activeEncoded == lastActiveEncoded && colorFlags == lastFgFlags) {
                lastGlyphFgArgb
            } else {
                val resolved = if (isReverse) {
                    lut.resolveBackgroundArgb(activeEncoded)
                } else {
                    lut.resolveForegroundArgb(activeEncoded, isDim = (colorFlags and CellData.MOD_DIM.toInt()) != 0)
                }
                hasCachedFg = true
                lastActiveEncoded = activeEncoded
                lastFgFlags = colorFlags
                lastGlyphFgArgb = resolved
                resolved
            }

            if (symLen == 1) {
                if (firstCode in TerminalGlyphLayout.FIRST_ASCII..TerminalGlyphLayout.LAST_ASCII) {
                    val styleIdx = TerminalGlyphLayout.styleIndex(
                        isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                        isItalic = (modInt and CellData.MOD_ITALIC.toInt()) != 0,
                    )
                    val table = tableForStyle(styleIdx)
                    val asciiIdx = firstCode - TerminalGlyphLayout.FIRST_ASCII
                    val glyphId = table.glyphIds[asciiIdx]
                    val glyphFont = table.glyphFonts[asciiIdx]
                    if (glyphId > 0 && glyphFont != null) {
                        if (glyphBatch.count > 0 &&
                            (styleIdx != activeStyleIdx || fgArgb != activeFgArgb || glyphFont != activeFont)
                        ) {
                            val fontToFlush = activeFont
                            if (fontToFlush != null) {
                                flushGlyphBatch(glyphBatch, activeStyleIdx, activeFgArgb, fontToFlush)
                            }
                            glyphBatch.clear()
                        }
                        activeStyleIdx = styleIdx
                        activeFgArgb = fgArgb
                        activeFont = glyphFont
                        table.layout.appendGlyph(
                            batch = glyphBatch,
                            glyphId = glyphId,
                            originX = 0f,
                            originY = yPx,
                            colOffset = col,
                            glyphOffsetX = table.glyphOffsetsX[asciiIdx],
                        )
                        continue
                    }
                }

                if (firstCode in 0x2500..0x259F) {
                    if (glyphBatch.count > 0) {
                        val fontToFlush = activeFont
                        if (fontToFlush != null) {
                            flushGlyphBatch(glyphBatch, activeStyleIdx, activeFgArgb, fontToFlush)
                        }
                        glyphBatch.clear()
                    }
                    val cellX = col * cellWidthPx
                    val handled = emitBoxOrBlockElement(
                        code = firstCode,
                        cellX = cellX,
                        cellY = yPx,
                        cellWidth = cellWidthPx,
                        cellHeight = cellHeightPx,
                        isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                        drawHLine = { x1, x2, y, stroke -> drawBoxHLine(x1, x2, y, stroke, fgArgb) },
                        drawVLine = { x, y1, y2, stroke -> drawBoxVLine(x, y1, y2, stroke, fgArgb) },
                        drawRect = { left, top, width, height, alphaOverride ->
                            drawBoxRect(left, top, width, height, fgArgb, alphaOverride)
                        },
                    )
                    if (handled) continue
                }
            }

            if (glyphBatch.count > 0) {
                val fontToFlush = activeFont
                if (fontToFlush != null) {
                    flushGlyphBatch(glyphBatch, activeStyleIdx, activeFgArgb, fontToFlush)
                }
                glyphBatch.clear()
            }
            val styleIdx = TerminalGlyphLayout.styleIndex(
                isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                isItalic = (modInt and CellData.MOD_ITALIC.toInt()) != 0,
            )
            drawFallbackSymbol(symbol, styleIdx, fgArgb, col * cellWidthPx, yPx)
        }

        if (glyphBatch.count > 0) {
            val fontToFlush = activeFont
            if (fontToFlush != null) {
                flushGlyphBatch(glyphBatch, activeStyleIdx, activeFgArgb, fontToFlush)
            }
            glyphBatch.clear()
        }
    }
}
