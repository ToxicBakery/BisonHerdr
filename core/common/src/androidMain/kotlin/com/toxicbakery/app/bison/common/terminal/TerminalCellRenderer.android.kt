package com.toxicbakery.app.bison.common.terminal

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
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
import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.math.max
import kotlin.math.min

@Composable
internal actual fun rememberTerminalCellRenderer(
    textMeasurer: TextMeasurer,
): TerminalCellRenderer = remember {
    AndroidTerminalCellRenderer()
}

/**
 * Direct native-canvas terminal cell renderer for Android.
 *
 * Uses pre-shaped ASCII glyph tables from `TextRunShaper` and draws consecutive same-style runs
 * directly onto `nativeCanvas` through batched `Canvas.drawGlyphs` calls. Draws box elements as
 * geometric primitives and non-ASCII symbols through `Canvas.drawText`.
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
        style = Paint.Style.FILL
        isAntiAlias = true
        isSubpixelText = true
    }

    private val fallbackPaints: Array<Paint> = Array(TerminalGlyphLayout.STYLE_COUNT) { styleIdx ->
        createMonospaceTextPaint(styleIdx)
    }

    private val scratchPath: Path = Path()
    private val glyphRunBatch: GlyphRunBatch = GlyphRunBatch(initialCapacity = 256)
    private val nonBlankRows: TerminalRowIndexBuffer = TerminalRowIndexBuffer(initialCapacity = 64)

    private val fallbackAdvances: HashMap<String, FloatArray> = HashMap(64)
    private val fallbackBaselines: FloatArray = FloatArray(TerminalGlyphLayout.STYLE_COUNT)

    private var cachedColorLut: TerminalColorLut? = null
    private var cachedGlyphTableSet: AndroidAsciiGlyphTableSet? = null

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
        if (frameWidth <= 0 || frameHeight <= 0 || frame.cells.isEmpty()) return

        val firstCol = max(0, gridFit.firstVisibleCol)
        val firstRow = max(0, gridFit.firstVisibleRow)
        val endCol = min(frameWidth, gridFit.firstVisibleCol + gridFit.visibleCols)
        val endRow = min(frameHeight, gridFit.firstVisibleRow + gridFit.visibleRows)
        if (endCol <= firstCol || endRow <= firstRow) return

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

        emitBatchedTerminalFrame(
            frame = frame,
            firstCol = firstCol,
            firstRow = firstRow,
            endCol = endCol,
            endRow = endRow,
            cellWidthPx = cellWidth,
            cellHeightPx = cellHeight,
            lut = lut,
            predictiveEchoUnderlines = predictiveEchoUnderlines,
            glyphBatch = glyphRunBatch,
            nonBlankRows = nonBlankRows,
            drawBackgroundRect = { xPx, yPx, widthPx, heightPx, bgArgb ->
                fillPaint.color = bgArgb
                nativeCanvas.drawRect(
                    xPx,
                    yPx,
                    xPx + widthPx + 0.5f,
                    yPx + heightPx + 0.5f,
                    fillPaint,
                )
            },
            drawUnderline = { startX, endX, yPx, fgArgb ->
                val lineY = yPx + cellHeight - lineStroke
                linePaint.color = fgArgb
                linePaint.strokeWidth = lineStroke
                nativeCanvas.drawLine(startX, lineY, endX, lineY, linePaint)
            },
            drawStrikethrough = { startX, endX, yPx, fgArgb ->
                val lineY = yPx + cellHeight * 0.52f
                linePaint.color = fgArgb
                linePaint.strokeWidth = lineStroke
                nativeCanvas.drawLine(startX, lineY, endX, lineY, linePaint)
            },
            drawCurlyUnderline = { startX, endX, yPx, colorArgb ->
                drawCurlyUnderlineNative(
                    canvas = nativeCanvas,
                    startX = startX,
                    endX = endX,
                    baselineY = yPx + curlyBaselineOffset,
                    waveLength = curlyWaveLen,
                    amplitude = curlyAmplitude,
                    colorArgb = colorArgb,
                    strokeWidth = curlyStrokeWidth,
                )
            },
            tableForStyle = { styleIdx -> glyphTableSet.tableForStyle(styleIdx) },
            flushGlyphBatch = { batch, styleIdx, fgArgb, font ->
                glyphDrawPaint.color = fgArgb
                val wantBold = (styleIdx and 1) != 0
                val wantItalic = (styleIdx and 2) != 0
                val fontStyle = font.style
                glyphDrawPaint.isFakeBoldText = wantBold && fontStyle.weight < FontStyle.FONT_WEIGHT_BOLD
                glyphDrawPaint.textSkewX =
                    if (wantItalic && fontStyle.slant != FontStyle.FONT_SLANT_ITALIC) SYNTHETIC_ITALIC_SKEW else 0f
                nativeCanvas.drawGlyphs(
                    batch.glyphIds,
                    0,
                    batch.positions,
                    0,
                    batch.count,
                    font,
                    glyphDrawPaint,
                )
            },
            drawBoxHLine = { x1, x2, y, stroke, fgArgb ->
                linePaint.color = fgArgb
                linePaint.strokeWidth = stroke
                nativeCanvas.drawLine(x1, y, x2, y, linePaint)
            },
            drawBoxVLine = { x, y1, y2, stroke, fgArgb ->
                linePaint.color = fgArgb
                linePaint.strokeWidth = stroke
                nativeCanvas.drawLine(x, y1, x, y2, linePaint)
            },
            drawBoxRect = { left, top, width, height, fgArgb, alphaOverride ->
                fillPaint.color = if (alphaOverride >= 0f) {
                    applyAlphaOverrideArgb(fgArgb, alphaOverride)
                } else {
                    fgArgb
                }
                nativeCanvas.drawRect(left, top, left + width, top + height, fillPaint)
            },
            drawFallbackSymbol = { symbol, styleIdx, fgArgb, cellX, cellY ->
                val paint = fallbackPaints[styleIdx]
                paint.color = fgArgb
                val advance = lookupOrMeasureFallbackAdvance(symbol, styleIdx, paint)
                val offsetX = cellX + max(0f, (cellWidth - advance) * 0.5f)
                nativeCanvas.drawText(symbol, offsetX, cellY + fallbackBaselines[styleIdx], paint)
            },
        )
    }

    override fun dispose() {
        cachedGlyphTableSet = null
        cachedColorLut = null
        fallbackAdvances.clear()
        glyphRunBatch.clear()
        nonBlankRows.clear()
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
        for (styleIdx in fallbackPaints.indices) {
            val paint = fallbackPaints[styleIdx]
            paint.textSize = renderFontSizePx
            val fm = paint.fontMetrics
            fallbackBaselines[styleIdx] = TerminalGlyphLayout.baselineInCell(
                cellHeightPx = cellHeightPx,
                ascentPx = fm.ascent,
                descentPx = fm.descent,
            )
        }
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
            style = Paint.Style.FILL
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

/**
 * Holds lazily shaped printable ASCII glyph tables for the 4 font styles (`TextRunShaper`).
 */
private class AndroidAsciiGlyphTableSet(
    val renderFontSizePx: Float,
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    private val paints: Array<Paint>,
) {
    private val styleTables: Array<TerminalStyleGlyphTable<Font>?> = arrayOfNulls(TerminalGlyphLayout.STYLE_COUNT)

    fun tableForStyle(styleIdx: Int): TerminalStyleGlyphTable<Font> {
        val existing = styleTables[styleIdx]
        if (existing != null) return existing
        val built = buildStyleTable(styleIdx)
        styleTables[styleIdx] = built
        return built
    }

    private fun buildStyleTable(styleIdx: Int): TerminalStyleGlyphTable<Font> {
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
        val internedFonts = ArrayList<Font>(4)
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
                val glyphId = shaped.getGlyphId(0)
                if (glyphId > 0) {
                    val rawFont = shaped.getFont(0)
                    val internedFont = internedFonts.firstOrNull { it == rawFont }
                        ?: rawFont.also { internedFonts.add(it) }
                    glyphIds[i] = glyphId
                    glyphFonts[i] = internedFont
                    glyphOffsetsX[i] = layout.centeredOffsetX(shaped.advance)
                }
            }
        }

        return TerminalStyleGlyphTable(
            layout = layout,
            glyphIds = glyphIds,
            glyphFonts = glyphFonts,
            glyphOffsetsX = glyphOffsetsX,
        )
    }
}
