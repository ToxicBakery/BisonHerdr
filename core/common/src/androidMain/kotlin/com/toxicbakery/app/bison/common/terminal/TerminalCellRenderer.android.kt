package com.toxicbakery.app.bison.common.terminal

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RenderNode
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontStyle
import android.graphics.text.TextRunShaper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.sp
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

@Composable
internal actual fun rememberTerminalCellRenderer(
    textMeasurer: TextMeasurer,
): TerminalCellRenderer = remember {
    AndroidTerminalCellRenderer()
}

/**
 * Android fast-path terminal cell renderer.
 *
 * Uses pre-shaped ASCII glyph tables with batched `Canvas.drawGlyphs` calls (Skia GPU glyph atlas)
 * and a content-addressed per-row `RenderNode` cache on hardware-accelerated canvases. Falls back
 * cleanly to direct native canvas draw calls on software canvases and keeps batched glyph draws.
 */
internal class AndroidTerminalCellRenderer : TerminalCellRenderer {

    private val fillPaint: Paint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    private val linePaint: Paint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = true
        strokeCap = Paint.Cap.BUTT
    }

    private val curlyPaint: Paint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
    }

    private val glyphDrawPaint: Paint = Paint().apply {
        isAntiAlias = true
        isSubpixelText = true
    }

    private val fallbackPaints: Array<Paint> = Array(TerminalGlyphLayout.STYLE_COUNT) { styleIdx ->
        createMonospaceTextPaint(styleIdx)
    }

    private val scratchPath: Path = Path()
    private val fpScratch: RowFingerprintScratch = RowFingerprintScratch()
    private val glyphRunBatch: GlyphRunBatch = GlyphRunBatch(initialCapacity = 256)

    private val fallbackAdvances: HashMap<String, FloatArray> = HashMap(64)
    private var fallbackBaselineInCellPx: Float = 0f

    private var cachedColorLut: TerminalColorLut? = null
    private var cachedGlyphTableSet: AndroidAsciiGlyphTableSet? = null

    internal val rowCache: TerminalRowCache<RenderNode> = TerminalRowCache(
        createEntry = { RenderNode("bisonTerminalRow") },
        resetEntry = { it.discardDisplayList() },
    )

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
        val firstCol = gridFit.firstVisibleCol
        val firstRow = gridFit.firstVisibleRow
        val endCol = min(frameWidth, firstCol + gridFit.visibleCols)
        val endRow = min(frameHeight, firstRow + gridFit.visibleRows)
        if (endCol <= firstCol || endRow <= firstRow || cellsSize == 0) return

        val cellWidth = gridFit.cellWidthPx
        val cellHeight = gridFit.cellHeightPx
        val renderFontSizePx = with(drawScope) { renderFontSizeSp.sp.toPx() }
        val nativeCanvas = drawScope.drawContext.canvas.nativeCanvas
        val lut = getOrCreateColorLut(palette)
        val glyphTableSet = getOrCreateGlyphTableSet(renderFontSizePx, cellWidth, cellHeight)

        val densityPx = drawScope.density
        val lineStroke = max(1f, cellHeight * 0.07f)
        val curlyWaveLen = (6f * densityPx).coerceAtLeast(4f)
        val curlyAmplitude = 1.5f * densityPx
        val curlyBaselineOffset = cellHeight - 2f * densityPx
        val curlyStrokeWidth = 1.2f * densityPx

        val rowLeftPx = firstCol * cellWidth
        val rowWidthPx = (endCol - firstCol) * cellWidth
        val nodeWidthPx = max(1, ceil(rowWidthPx + 2f).toInt())
        val nodeHeightPx = max(1, ceil(cellHeight + 2f).toInt())
        val useRenderNodes = nativeCanvas.isHardwareAccelerated

        if (useRenderNodes) {
            rowCache.beginFrame(
                firstCol = firstCol,
                endCol = endCol,
                cellWidthPx = cellWidth,
                cellHeightPx = cellHeight,
                renderFontSizeSp = renderFontSizeSp,
                density = densityPx,
                fontScale = drawScope.fontScale,
                palette = palette,
                predictiveEchoUnderlines = predictiveEchoUnderlines,
                visibleRows = endRow - firstRow,
            )
        }

        for (row in firstRow until endRow) {
            val rowBase = row * frameWidth
            if (rowBase >= cellsSize) break
            val rowEndCol = min(endCol, cellsSize - rowBase)
            if (rowEndCol <= firstCol) continue

            val rowTopPx = row * cellHeight
            if (useRenderNodes) {
                computeRowFingerprint(
                    cells = cells,
                    rowBase = rowBase,
                    firstCol = firstCol,
                    rowEndCol = rowEndCol,
                    predictiveEchoUnderlines = predictiveEchoUnderlines,
                    out = fpScratch,
                )
                if (fpScratch.isBlank) continue

                val node = rowCache.acquire(fpScratch.hashA, fpScratch.hashB) { renderNode ->
                    renderNode.setPosition(0, 0, nodeWidthPx, nodeHeightPx)
                    renderNode.setClipToBounds(false)
                    val recordingCanvas = renderNode.beginRecording(nodeWidthPx, nodeHeightPx)
                    try {
                        drawSingleRowNative(
                            canvas = recordingCanvas,
                            cells = cells,
                            rowBase = rowBase,
                            firstCol = firstCol,
                            rowEndCol = rowEndCol,
                            originX = 0f,
                            originY = 0f,
                            cellWidth = cellWidth,
                            cellHeight = cellHeight,
                            lineStroke = lineStroke,
                            curlyWaveLen = curlyWaveLen,
                            curlyAmplitude = curlyAmplitude,
                            curlyBaselineOffset = curlyBaselineOffset,
                            curlyStrokeWidth = curlyStrokeWidth,
                            lut = lut,
                            glyphTableSet = glyphTableSet,
                            predictiveEchoUnderlines = predictiveEchoUnderlines,
                        )
                    } finally {
                        renderNode.endRecording()
                    }
                }
                nativeCanvas.save()
                nativeCanvas.translate(rowLeftPx, rowTopPx)
                nativeCanvas.drawRenderNode(node)
                nativeCanvas.restore()
            } else {
                if (isTerminalRowBlank(cells, rowBase, firstCol, rowEndCol, predictiveEchoUnderlines)) {
                    continue
                }
                drawSingleRowNative(
                    canvas = nativeCanvas,
                    cells = cells,
                    rowBase = rowBase,
                    firstCol = firstCol,
                    rowEndCol = rowEndCol,
                    originX = rowLeftPx,
                    originY = rowTopPx,
                    cellWidth = cellWidth,
                    cellHeight = cellHeight,
                    lineStroke = lineStroke,
                    curlyWaveLen = curlyWaveLen,
                    curlyAmplitude = curlyAmplitude,
                    curlyBaselineOffset = curlyBaselineOffset,
                    curlyStrokeWidth = curlyStrokeWidth,
                    lut = lut,
                    glyphTableSet = glyphTableSet,
                    predictiveEchoUnderlines = predictiveEchoUnderlines,
                )
            }
        }
    }

    override fun dispose() {
        rowCache.dispose()
        cachedGlyphTableSet = null
        cachedColorLut = null
        fallbackAdvances.clear()
    }

    private fun drawSingleRowNative(
        canvas: Canvas,
        cells: List<CellData>,
        rowBase: Int,
        firstCol: Int,
        rowEndCol: Int,
        originX: Float,
        originY: Float,
        cellWidth: Float,
        cellHeight: Float,
        lineStroke: Float,
        curlyWaveLen: Float,
        curlyAmplitude: Float,
        curlyBaselineOffset: Float,
        curlyStrokeWidth: Float,
        lut: TerminalColorLut,
        glyphTableSet: AndroidAsciiGlyphTableSet,
        predictiveEchoUnderlines: Boolean,
    ) {
        // Pass 1: Contiguous cell backgrounds and line decorations.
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

            val xPx = originX + (col - firstCol) * cellWidth
            val runWidthPx = (runEnd - col) * cellWidth

            if (bgArgb != lut.defaultBgArgb) {
                fillPaint.color = bgArgb
                canvas.drawRect(
                    xPx,
                    originY,
                    xPx + runWidthPx + 0.5f,
                    originY + cellHeight + 0.5f,
                    fillPaint,
                )
            }

            if (cell.isUnderline || (predictiveEchoUnderlines && cell.isPredictedEcho)) {
                val lineY = originY + cellHeight - lineStroke
                linePaint.color = fgArgb
                linePaint.strokeWidth = lineStroke
                canvas.drawLine(xPx, lineY, xPx + runWidthPx, lineY, linePaint)
            }

            if (cell.isStrikethrough) {
                val lineY = originY + cellHeight * 0.52f
                linePaint.color = fgArgb
                linePaint.strokeWidth = lineStroke
                canvas.drawLine(xPx, lineY, xPx + runWidthPx, lineY, linePaint)
            }

            if (cell.isCurlyUnderline) {
                drawCurlyUnderlineNative(
                    canvas = canvas,
                    startX = xPx,
                    endX = xPx + runWidthPx,
                    baselineY = originY + curlyBaselineOffset,
                    waveLength = curlyWaveLen,
                    amplitude = curlyAmplitude,
                    colorArgb = lut.redArgb,
                    strokeWidth = curlyStrokeWidth,
                )
            }

            col = runEnd
        }

        // Pass 2: Batch printable ASCII into Canvas.drawGlyphs runs; draw box elements and fallback Unicode.
        glyphRunBatch.clear()
        var activeStyleIdx = -1
        var activeFgArgb = 0
        var activeFont: Font? = null

        var hasCachedFg = false
        var lastActiveEncoded = 0u
        var lastFgFlags = 0
        var lastGlyphFgArgb = lut.defaultFgArgb

        fun flushGlyphBatch() {
            val count = glyphRunBatch.count
            val font = activeFont
            if (count <= 0 || font == null) return
            glyphDrawPaint.color = activeFgArgb
            val wantBold = (activeStyleIdx and 1) != 0
            val wantItalic = (activeStyleIdx and 2) != 0
            val fontStyle = font.style
            glyphDrawPaint.isFakeBoldText = wantBold && fontStyle.weight < FontStyle.FONT_WEIGHT_BOLD
            glyphDrawPaint.textSkewX =
                if (wantItalic && fontStyle.slant != FontStyle.FONT_SLANT_ITALIC) SYNTHETIC_ITALIC_SKEW else 0f
            canvas.drawGlyphs(
                glyphRunBatch.glyphIds,
                0,
                glyphRunBatch.positions,
                0,
                count,
                font,
                glyphDrawPaint,
            )
            glyphRunBatch.clear()
        }

        for (c in firstCol until rowEndCol) {
            val cell = cells[rowBase + c]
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

            val colOffset = c - firstCol
            if (symLen == 1) {
                if (firstCode in TerminalGlyphLayout.FIRST_ASCII..TerminalGlyphLayout.LAST_ASCII) {
                    val styleIdx = TerminalGlyphLayout.styleIndex(
                        isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                        isItalic = (modInt and CellData.MOD_ITALIC.toInt()) != 0,
                    )
                    val table = glyphTableSet.tableForStyle(styleIdx)
                    val asciiIdx = firstCode - TerminalGlyphLayout.FIRST_ASCII
                    val glyphId = table.glyphIds[asciiIdx]
                    val glyphFont = table.glyphFonts[asciiIdx]
                    if (glyphId >= 0 && glyphFont != null) {
                        if (glyphRunBatch.count > 0 &&
                            (styleIdx != activeStyleIdx || fgArgb != activeFgArgb || glyphFont !== activeFont)
                        ) {
                            flushGlyphBatch()
                        }
                        activeStyleIdx = styleIdx
                        activeFgArgb = fgArgb
                        activeFont = glyphFont
                        table.layout.appendGlyph(
                            batch = glyphRunBatch,
                            glyphId = glyphId,
                            originX = originX,
                            originY = originY,
                            colOffset = colOffset,
                            glyphOffsetX = table.glyphOffsetsX[asciiIdx],
                        )
                        continue
                    }
                }

                if (firstCode in 0x2500..0x259F) {
                    flushGlyphBatch()
                    val cellX = originX + colOffset * cellWidth
                    val handled = emitBoxOrBlockElement(
                        code = firstCode,
                        cellX = cellX,
                        cellY = originY,
                        cellWidth = cellWidth,
                        cellHeight = cellHeight,
                        isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                        drawHLine = { x1, x2, y, stroke ->
                            linePaint.color = fgArgb
                            linePaint.strokeWidth = stroke
                            canvas.drawLine(x1, y, x2, y, linePaint)
                        },
                        drawVLine = { x, y1, y2, stroke ->
                            linePaint.color = fgArgb
                            linePaint.strokeWidth = stroke
                            canvas.drawLine(x, y1, x, y2, linePaint)
                        },
                        drawRect = { left, top, width, height, alphaOverride ->
                            fillPaint.color = if (alphaOverride >= 0f) {
                                applyAlphaOverrideArgb(fgArgb, alphaOverride)
                            } else {
                                fgArgb
                            }
                            canvas.drawRect(left, top, left + width, top + height, fillPaint)
                        },
                    )
                    if (handled) continue
                }
            }

            flushGlyphBatch()
            val styleIdx = TerminalGlyphLayout.styleIndex(
                isBold = (modInt and CellData.MOD_BOLD.toInt()) != 0,
                isItalic = (modInt and CellData.MOD_ITALIC.toInt()) != 0,
            )
            val paint = fallbackPaints[styleIdx]
            paint.color = fgArgb
            val advance = lookupOrMeasureFallbackAdvance(symbol, styleIdx, paint)
            val offsetX = originX + colOffset * cellWidth + max(0f, (cellWidth - advance) * 0.5f)
            canvas.drawText(symbol, offsetX, originY + fallbackBaselineInCellPx, paint)
        }

        flushGlyphBatch()
    }

    private fun drawCurlyUnderlineNative(
        canvas: Canvas,
        startX: Float,
        endX: Float,
        baselineY: Float,
        waveLength: Float,
        amplitude: Float,
        colorArgb: Int,
        strokeWidth: Float,
    ) {
        scratchPath.rewind()
        scratchPath.moveTo(startX, baselineY)
        var x = startX
        var up = true
        while (x < endX) {
            val nextX = min(x + waveLength * 0.5f, endX)
            val midX = (x + nextX) * 0.5f
            val controlY = if (up) baselineY - amplitude else baselineY + amplitude
            scratchPath.quadTo(midX, controlY, nextX, baselineY)
            x = nextX
            up = !up
        }
        curlyPaint.color = colorArgb
        curlyPaint.strokeWidth = strokeWidth
        canvas.drawPath(scratchPath, curlyPaint)
    }

    private fun lookupOrMeasureFallbackAdvance(symbol: String, styleIdx: Int, paint: Paint): Float {
        if (fallbackAdvances.size > MAX_FALLBACK_ADVANCES) {
            fallbackAdvances.clear()
        }
        var perStyle = fallbackAdvances[symbol]
        if (perStyle == null) {
            perStyle = FloatArray(TerminalGlyphLayout.STYLE_COUNT) { Float.NaN }
            fallbackAdvances[symbol] = perStyle
        }
        val cached = perStyle[styleIdx]
        if (!cached.isNaN()) return cached
        val measured = paint.measureText(symbol)
        perStyle[styleIdx] = measured
        return measured
    }

    private fun getOrCreateColorLut(palette: BisonThemePalette): TerminalColorLut {
        val current = cachedColorLut
        if (current != null && (current.palette === palette || current.palette == palette)) {
            return current
        }
        return TerminalColorLut(palette).also { cachedColorLut = it }
    }

    private fun getOrCreateGlyphTableSet(
        renderFontSizePx: Float,
        cellWidthPx: Float,
        cellHeightPx: Float,
    ): AndroidAsciiGlyphTableSet {
        val current = cachedGlyphTableSet
        if (current != null &&
            current.renderFontSizePx.toRawBits() == renderFontSizePx.toRawBits() &&
            current.cellWidthPx.toRawBits() == cellWidthPx.toRawBits() &&
            current.cellHeightPx.toRawBits() == cellHeightPx.toRawBits()
        ) {
            return current
        }
        glyphDrawPaint.textSize = renderFontSizePx
        for (paint in fallbackPaints) {
            paint.textSize = renderFontSizePx
        }
        val fm = fallbackPaints[0].fontMetrics
        fallbackBaselineInCellPx = (cellHeightPx - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
        fallbackAdvances.clear()
        return AndroidAsciiGlyphTableSet(
            renderFontSizePx = renderFontSizePx,
            cellWidthPx = cellWidthPx,
            cellHeightPx = cellHeightPx,
            paints = fallbackPaints,
        ).also { cachedGlyphTableSet = it }
    }

    private companion object {
        const val MAX_FALLBACK_ADVANCES = 256
        const val SYNTHETIC_ITALIC_SKEW = -0.25f

        fun createMonospaceTextPaint(styleIdx: Int): Paint = Paint().apply {
            isAntiAlias = true
            isSubpixelText = true
            typeface = when (styleIdx) {
                1 -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                2 -> Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
                3 -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)
                else -> Typeface.MONOSPACE
            }
        }
    }
}

private class AndroidStyleGlyphTable(
    val layout: TerminalGlyphLayout,
    val glyphIds: IntArray,
    val glyphFonts: Array<Font?>,
    val glyphOffsetsX: FloatArray,
)

/**
 * Holds lazily shaped printable ASCII glyph tables for the 4 font styles (`TextRunShaper`).
 */
private class AndroidAsciiGlyphTableSet(
    val renderFontSizePx: Float,
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    private val paints: Array<Paint>,
) {
    private val styleTables: Array<AndroidStyleGlyphTable?> = arrayOfNulls(TerminalGlyphLayout.STYLE_COUNT)

    fun tableForStyle(styleIdx: Int): AndroidStyleGlyphTable {
        val existing = styleTables[styleIdx]
        if (existing != null) return existing
        val built = buildStyleTable(styleIdx)
        styleTables[styleIdx] = built
        return built
    }

    private fun buildStyleTable(styleIdx: Int): AndroidStyleGlyphTable {
        val shapePaint = Paint(paints[styleIdx]).apply {
            textSize = renderFontSizePx
            isAntiAlias = true
            isSubpixelText = true
        }
        val fm = shapePaint.fontMetrics
        val layout = TerminalGlyphLayout(
            cellWidthPx = cellWidthPx,
            cellHeightPx = cellHeightPx,
            ascentPx = fm.ascent,
            descentPx = fm.descent,
        )

        val glyphIds = IntArray(TerminalGlyphLayout.ASCII_COUNT) { -1 }
        val glyphFonts = arrayOfNulls<Font>(TerminalGlyphLayout.ASCII_COUNT)
        val glyphOffsetsX = FloatArray(TerminalGlyphLayout.ASCII_COUNT)
        val singleChar = CharArray(1)

        for (i in 0 until TerminalGlyphLayout.ASCII_COUNT) {
            singleChar[0] = (TerminalGlyphLayout.FIRST_ASCII + i).toChar()
            val shaped = TextRunShaper.shapeTextRun(
                singleChar,
                0,
                1,
                0,
                1,
                0f,
                0f,
                false,
                shapePaint,
            )
            if (shaped.glyphCount() == 1) {
                glyphIds[i] = shaped.getGlyphId(0)
                glyphFonts[i] = shaped.getFont(0)
                glyphOffsetsX[i] = layout.centeredOffsetX(shaped.advance)
            }
        }

        return AndroidStyleGlyphTable(
            layout = layout,
            glyphIds = glyphIds,
            glyphFonts = glyphFonts,
            glyphOffsetsX = glyphOffsetsX,
        )
    }
}
