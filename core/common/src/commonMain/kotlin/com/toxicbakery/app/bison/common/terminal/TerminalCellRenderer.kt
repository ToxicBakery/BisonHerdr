package com.toxicbakery.app.bison.common.terminal

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.math.max
import kotlin.math.min

/**
 * Platform-optimized terminal cell renderer for [TerminalSurfaceCanvas].
 *
 * The caller translates the canvas origin to cell `(0, 0)` and clips to the visible grid before
 * a call to [drawFrameCells].
 */
internal interface TerminalCellRenderer {
    fun drawFrameCells(
        drawScope: DrawScope,
        frame: FrameData,
        gridFit: TerminalGridFit,
        renderFontSizeSp: Float,
        palette: BisonThemePalette,
        predictiveEchoUnderlines: Boolean,
    )

    fun dispose() {}
}

@Composable
internal expect fun rememberTerminalCellRenderer(
    textMeasurer: TextMeasurer,
): TerminalCellRenderer

/**
 * Compose [DrawScope] terminal cell renderer used on JVM desktop and in common parity tests.
 *
 * Uses [TerminalColorLut], direct cell array access, blank-row skip, lazy ASCII glyph measurement,
 * and a bounded non-ASCII layout cache.
 */
internal class ComposeTerminalCellRenderer(
    private val textMeasurer: TextMeasurer,
) : TerminalCellRenderer {

    private var cachedColorLut: TerminalColorLut? = null
    private var cachedFontSizeSpBits: Int = 0
    private var cachedDensityBits: Int = 0
    private var cachedFontScaleBits: Int = 0
    private var hasStyleCache: Boolean = false

    private lateinit var styles: Array<TextStyle>
    private val asciiLayouts: Array<Array<TextLayoutResult?>> = Array(TerminalGlyphLayout.STYLE_COUNT) {
        arrayOfNulls(TerminalGlyphLayout.ASCII_COUNT)
    }
    private val fallbackSymbolLayouts: HashMap<String, Array<TextLayoutResult?>> = HashMap(64)

    private val scratchPath: Path = Path()
    private val nonBlankRows: TerminalRowIndexBuffer = TerminalRowIndexBuffer(initialCapacity = 64)
    private var cachedCurlyStrokeDensityBits: Int = 0
    private var cachedCurlyStroke: Stroke = Stroke(width = 1.2f)

    override fun drawFrameCells(
        drawScope: DrawScope,
        frame: FrameData,
        gridFit: TerminalGridFit,
        renderFontSizeSp: Float,
        palette: BisonThemePalette,
        predictiveEchoUnderlines: Boolean,
    ) {
        val frameWidth = frame.width.toInt()
        val frameHeight = frame.height.toInt()
        val cells = frame.cells
        val cellsSize = cells.size
        val firstCol = max(0, gridFit.firstVisibleCol)
        val firstRow = max(0, gridFit.firstVisibleRow)
        val endCol = min(frameWidth, gridFit.firstVisibleCol + gridFit.visibleCols)
        val endRow = min(frameHeight, gridFit.firstVisibleRow + gridFit.visibleRows)
        if (frameWidth <= 0 || endCol <= firstCol || endRow <= firstRow || cellsSize == 0) return

        nonBlankRows.clear()
        for (row in firstRow until endRow) {
            val rowBase = row * frameWidth
            if (rowBase >= cellsSize) break
            val rowEndCol = min(endCol, cellsSize - rowBase)
            if (rowEndCol <= firstCol) continue
            if (!isTerminalRowBlank(cells, rowBase, firstCol, rowEndCol, predictiveEchoUnderlines)) {
                nonBlankRows.add(row)
            }
        }
        val nonBlankCount = nonBlankRows.count
        if (nonBlankCount == 0) return
        val rowIndices = nonBlankRows.rows

        val lut = getOrCreateColorLut(palette)
        ensureStyles(renderFontSizeSp, drawScope.density, drawScope.fontScale)

        val cellWidth = gridFit.cellWidthPx
        val cellHeight = gridFit.cellHeightPx
        val lineStroke = max(1f, cellHeight * 0.07f)
        val curlyStroke = getOrCreateCurlyStroke(drawScope)
        val curlyWaveLen = with(drawScope) { 6.dp.toPx().coerceAtLeast(4f) }
        val curlyAmplitude = with(drawScope) { 1.5.dp.toPx() }
        val curlyBaselineOffset = cellHeight - with(drawScope) { 2.dp.toPx() }

        // Pass 1: Draw contiguous cell backgrounds and line decorations for all visible rows.
        for (rowIdx in 0 until nonBlankCount) {
            val row = rowIndices[rowIdx]
            val rowBase = row * frameWidth
            val rowEndCol = min(endCol, cellsSize - rowBase)
            val yPx = row * cellHeight

            drawRowBackgroundsAndDecorations(
                drawScope = drawScope,
                cells = cells,
                rowBase = rowBase,
                firstCol = firstCol,
                rowEndCol = rowEndCol,
                yPx = yPx,
                cellWidth = cellWidth,
                cellHeight = cellHeight,
                lineStroke = lineStroke,
                curlyWaveLen = curlyWaveLen,
                curlyAmplitude = curlyAmplitude,
                curlyBaselineOffset = curlyBaselineOffset,
                curlyStroke = curlyStroke,
                lut = lut,
                predictiveEchoUnderlines = predictiveEchoUnderlines,
            )
        }

        // Pass 2: Draw glyphs and box elements at exact (col * cellWidth, row * cellHeight) slots.
        for (rowIdx in 0 until nonBlankCount) {
            val row = rowIndices[rowIdx]
            val rowBase = row * frameWidth
            val rowEndCol = min(endCol, cellsSize - rowBase)
            val yPx = row * cellHeight

            drawRowGlyphs(
                drawScope = drawScope,
                cells = cells,
                rowBase = rowBase,
                firstCol = firstCol,
                rowEndCol = rowEndCol,
                yPx = yPx,
                cellWidth = cellWidth,
                cellHeight = cellHeight,
                lut = lut,
            )
        }
    }

    override fun dispose() {
        for (styleIdx in asciiLayouts.indices) {
            asciiLayouts[styleIdx].fill(null)
        }
        fallbackSymbolLayouts.clear()
        nonBlankRows.clear()
        cachedColorLut = null
        hasStyleCache = false
    }

    private fun drawRowBackgroundsAndDecorations(
        drawScope: DrawScope,
        cells: List<CellData>,
        rowBase: Int,
        firstCol: Int,
        rowEndCol: Int,
        yPx: Float,
        cellWidth: Float,
        cellHeight: Float,
        lineStroke: Float,
        curlyWaveLen: Float,
        curlyAmplitude: Float,
        curlyBaselineOffset: Float,
        curlyStroke: Stroke,
        lut: TerminalColorLut,
        predictiveEchoUnderlines: Boolean,
    ) {
        var col = firstCol
        var hasCachedColor = false
        var lastFgEnc = 0u
        var lastBgEnc = 0u
        var lastColorFlags = 0
        var lastFgColor = lut.defaultFg
        var lastBgColor = lut.defaultBg

        while (col < rowEndCol) {
            val cell = cells[rowBase + col]
            if (cell.skip) {
                col++
                continue
            }

            val cellFg = cell.fg
            val cellBg = cell.bg
            val cellMod = cell.modifier
            val colorFlags = cellMod.toInt() and (CellData.MOD_DIM.toInt() or CellData.MOD_REVERSE.toInt())

            val fgColor: Color
            val bgColor: Color
            if (hasCachedColor && cellFg == lastFgEnc && cellBg == lastBgEnc && colorFlags == lastColorFlags) {
                fgColor = lastFgColor
                bgColor = lastBgColor
            } else {
                val isDim = (colorFlags and CellData.MOD_DIM.toInt()) != 0
                val isReverse = (colorFlags and CellData.MOD_REVERSE.toInt()) != 0
                val rawFg = lut.resolveForeground(cellFg, isDim = isDim)
                val rawBg = lut.resolveBackground(cellBg)
                fgColor = if (isReverse) rawBg else rawFg
                bgColor = if (isReverse) rawFg else rawBg
                hasCachedColor = true
                lastFgEnc = cellFg
                lastBgEnc = cellBg
                lastColorFlags = colorFlags
                lastFgColor = fgColor
                lastBgColor = bgColor
            }

            var runEnd = col + 1
            while (runEnd < rowEndCol) {
                val next = cells[rowBase + runEnd]
                if (next.skip || next.fg != cellFg || next.bg != cellBg || next.modifier != cellMod) break
                runEnd++
            }

            val xPx = col * cellWidth
            val runWidthPx = (runEnd - col) * cellWidth

            if (bgColor != lut.defaultBg) {
                drawScope.drawRect(
                    color = bgColor,
                    topLeft = Offset(xPx, yPx),
                    size = Size(runWidthPx + 0.5f, cellHeight + 0.5f),
                )
            }

            if (cell.isUnderline || (predictiveEchoUnderlines && cell.isPredictedEcho)) {
                val lineY = yPx + cellHeight - lineStroke
                drawScope.drawLine(
                    color = fgColor,
                    start = Offset(xPx, lineY),
                    end = Offset(xPx + runWidthPx, lineY),
                    strokeWidth = lineStroke,
                )
            }

            if (cell.isStrikethrough) {
                val lineY = yPx + cellHeight * 0.52f
                drawScope.drawLine(
                    color = fgColor,
                    start = Offset(xPx, lineY),
                    end = Offset(xPx + runWidthPx, lineY),
                    strokeWidth = lineStroke,
                )
            }

            if (cell.isCurlyUnderline) {
                drawCurlyUnderline(
                    drawScope = drawScope,
                    startX = xPx,
                    endX = xPx + runWidthPx,
                    baselineY = yPx + curlyBaselineOffset,
                    waveLength = curlyWaveLen,
                    amplitude = curlyAmplitude,
                    color = lut.palette.red,
                    stroke = curlyStroke,
                )
            }

            col = runEnd
        }
    }

    private fun drawRowGlyphs(
        drawScope: DrawScope,
        cells: List<CellData>,
        rowBase: Int,
        firstCol: Int,
        rowEndCol: Int,
        yPx: Float,
        cellWidth: Float,
        cellHeight: Float,
        lut: TerminalColorLut,
    ) {
        var hasCachedFg = false
        var lastEncodedColor = 0u
        var lastColorFlags = 0
        var lastFgColor = lut.defaultFg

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

            val fgColor = if (hasCachedFg && activeEncoded == lastEncodedColor && colorFlags == lastColorFlags) {
                lastFgColor
            } else {
                val resolved = if (isReverse) {
                    lut.resolveBackground(activeEncoded)
                } else {
                    lut.resolveForeground(activeEncoded, isDim = (colorFlags and CellData.MOD_DIM.toInt()) != 0)
                }
                hasCachedFg = true
                lastEncodedColor = activeEncoded
                lastColorFlags = colorFlags
                lastFgColor = resolved
                resolved
            }

            val xPx = col * cellWidth
            if (symLen == 1 && firstCode in 0x2500..0x259F) {
                val handled = emitBoxOrBlockElement(
                    code = firstCode,
                    cellX = xPx,
                    cellY = yPx,
                    cellWidth = cellWidth,
                    cellHeight = cellHeight,
                    isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                    drawHLine = { x1, x2, y, stroke ->
                        drawScope.drawLine(
                            color = fgColor,
                            start = Offset(x1, y),
                            end = Offset(x2, y),
                            strokeWidth = stroke,
                        )
                    },
                    drawVLine = { x, y1, y2, stroke ->
                        drawScope.drawLine(
                            color = fgColor,
                            start = Offset(x, y1),
                            end = Offset(x, y2),
                            strokeWidth = stroke,
                        )
                    },
                    drawRect = { left, top, width, height, alphaOverride ->
                        val rectColor = if (alphaOverride >= 0f) fgColor.copy(alpha = alphaOverride) else fgColor
                        drawScope.drawRect(
                            color = rectColor,
                            topLeft = Offset(left, top),
                            size = Size(width, height),
                        )
                    },
                )
                if (handled) continue
            }

            val styleIdx = TerminalGlyphLayout.styleIndex(
                isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                isItalic = (modInt and CellData.MOD_ITALIC.toInt()) != 0,
            )
            val layoutResult = if (symLen == 1 && firstCode in TerminalGlyphLayout.FIRST_ASCII..TerminalGlyphLayout.LAST_ASCII) {
                lookupOrMeasureAscii(firstCode - TerminalGlyphLayout.FIRST_ASCII, styleIdx)
            } else {
                lookupOrMeasureFallback(symbol, styleIdx)
            }

            val offsetX = xPx + max(0f, (cellWidth - layoutResult.size.width) * 0.5f)
            val offsetY = yPx + (cellHeight - layoutResult.size.height) * 0.5f
            drawScope.drawText(
                textLayoutResult = layoutResult,
                color = fgColor,
                topLeft = Offset(offsetX, offsetY),
            )
        }
    }

    private fun lookupOrMeasureAscii(glyphIndex: Int, styleIdx: Int): TextLayoutResult {
        val bucket = asciiLayouts[styleIdx]
        val existing = bucket[glyphIndex]
        if (existing != null) return existing
        val measured = textMeasurer.measure(
            text = TerminalGlyphLayout.ASCII_STRINGS[glyphIndex],
            style = styles[styleIdx],
            softWrap = false,
            maxLines = 1,
        )
        bucket[glyphIndex] = measured
        return measured
    }

    private fun lookupOrMeasureFallback(symbol: String, styleIdx: Int): TextLayoutResult {
        if (fallbackSymbolLayouts.size > MAX_FALLBACK_SYMBOLS) {
            fallbackSymbolLayouts.clear()
        }
        val perStyle = fallbackSymbolLayouts.getOrPut(symbol) {
            arrayOfNulls(TerminalGlyphLayout.STYLE_COUNT)
        }
        val existing = perStyle[styleIdx]
        if (existing != null) return existing
        val measured = textMeasurer.measure(
            text = symbol,
            style = styles[styleIdx],
            softWrap = false,
            maxLines = 1,
        )
        perStyle[styleIdx] = measured
        return measured
    }

    private fun drawCurlyUnderline(
        drawScope: DrawScope,
        startX: Float,
        endX: Float,
        baselineY: Float,
        waveLength: Float,
        amplitude: Float,
        color: Color,
        stroke: Stroke,
    ) {
        scratchPath.rewind()
        scratchPath.moveTo(startX, baselineY)
        var x = startX
        var up = true
        while (x < endX) {
            val nextX = min(x + waveLength * 0.5f, endX)
            val midX = (x + nextX) * 0.5f
            val controlY = if (up) baselineY - amplitude else baselineY + amplitude
            scratchPath.quadraticTo(midX, controlY, nextX, baselineY)
            x = nextX
            up = !up
        }
        drawScope.drawPath(path = scratchPath, color = color, style = stroke)
    }

    private fun getOrCreateColorLut(palette: BisonThemePalette): TerminalColorLut {
        val current = cachedColorLut
        if (current != null && (current.palette === palette || current.palette == palette)) {
            return current
        }
        return TerminalColorLut(palette).also { cachedColorLut = it }
    }

    private fun getOrCreateCurlyStroke(drawScope: DrawScope): Stroke {
        val densityBits = drawScope.density.toRawBits()
        if (cachedCurlyStrokeDensityBits != densityBits) {
            cachedCurlyStrokeDensityBits = densityBits
            cachedCurlyStroke = Stroke(width = with(drawScope) { 1.2.dp.toPx() })
        }
        return cachedCurlyStroke
    }

    private fun ensureStyles(renderFontSizeSp: Float, density: Float, fontScale: Float) {
        val fsBits = renderFontSizeSp.toRawBits()
        val dBits = density.toRawBits()
        val scBits = fontScale.toRawBits()
        if (hasStyleCache &&
            cachedFontSizeSpBits == fsBits &&
            cachedDensityBits == dBits &&
            cachedFontScaleBits == scBits
        ) {
            return
        }
        cachedFontSizeSpBits = fsBits
        cachedDensityBits = dBits
        cachedFontScaleBits = scBits
        hasStyleCache = true

        val base = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = renderFontSizeSp.sp,
            color = Color.Unspecified,
            lineHeight = renderFontSizeSp.sp,
            textDecoration = TextDecoration.None,
        )
        styles = arrayOf(
            base.copy(fontWeight = FontWeight.Normal, fontStyle = FontStyle.Normal),
            base.copy(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Normal),
            base.copy(fontWeight = FontWeight.Normal, fontStyle = FontStyle.Italic),
            base.copy(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic),
        )
        for (styleIdx in asciiLayouts.indices) {
            asciiLayouts[styleIdx].fill(null)
        }
        fallbackSymbolLayouts.clear()
    }

    private companion object {
        const val MAX_FALLBACK_SYMBOLS = 256
    }
}
