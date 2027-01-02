package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalDirectRendererTest {

    private data class FakeFont(val name: String)

    private data class EmittedGlyph(
        val glyphId: Int,
        val x: Float,
        val y: Float,
    )

    private data class EmittedBatch(
        val styleIdx: Int,
        val fgArgb: Int,
        val font: FakeFont,
        val glyphs: List<EmittedGlyph>,
    )

    private data class EmittedRect(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val argb: Int,
    )

    private data class EmittedLine(
        val kind: String,
        val startX: Float,
        val endX: Float,
        val y: Float,
        val argb: Int,
    )

    private data class EmittedFallback(
        val symbol: String,
        val styleIdx: Int,
        val fgArgb: Int,
        val cellX: Float,
        val cellY: Float,
    )

    private class DirectDrawRecorder {
        val events = mutableListOf<String>()
        val backgrounds = mutableListOf<EmittedRect>()
        val lines = mutableListOf<EmittedLine>()
        val batches = mutableListOf<EmittedBatch>()
        val boxOps = mutableListOf<String>()
        val fallbacks = mutableListOf<EmittedFallback>()

        fun reset() {
            events.clear()
            backgrounds.clear()
            lines.clear()
            batches.clear()
            boxOps.clear()
            fallbacks.clear()
        }
    }

    private fun makeRow(
        cols: Int,
        text: String = "",
        cellTransform: (Int, CellData) -> CellData = { _, c -> c },
    ): MutableList<CellData> = MutableList(cols) { col ->
        val sym = if (col < text.length) text[col].toString() else " "
        cellTransform(col, CellData(symbol = sym))
    }

    private fun makeFrame(cols: Int, rows: List<List<CellData>>): FrameData {
        val flat = ArrayList<CellData>(cols * rows.size)
        for (row in rows) {
            flat.addAll(row)
        }
        return FrameData(
            width = cols.toUShort(),
            height = rows.size.toUShort(),
            cells = flat,
        )
    }

    private fun buildFakeTables(
        cellWidthPx: Float = 10f,
        cellHeightPx: Float = 20f,
        distinctFontPerChar: Boolean = false,
        zeroGlyphForChar: Char? = null,
        altFontForChar: Char? = null,
    ): Array<TerminalStyleGlyphTable<FakeFont>> {
        val layout = TerminalGlyphLayout(
            cellWidthPx = cellWidthPx,
            cellHeightPx = cellHeightPx,
            ascentPx = -15f,
            descentPx = 5f,
        )
        return Array(TerminalGlyphLayout.STYLE_COUNT) { styleIdx ->
            val sharedFont = FakeFont("mono-$styleIdx")
            val altFont = FakeFont("alt-$styleIdx")
            val ids = IntArray(TerminalGlyphLayout.ASCII_COUNT) { i ->
                val ch = (TerminalGlyphLayout.FIRST_ASCII + i).toChar()
                if (ch == zeroGlyphForChar) 0 else 100 + i
            }
            val fonts = Array<FakeFont?>(TerminalGlyphLayout.ASCII_COUNT) { i ->
                val ch = (TerminalGlyphLayout.FIRST_ASCII + i).toChar()
                when {
                    ch == altFontForChar -> altFont
                    distinctFontPerChar -> FakeFont("mono-$styleIdx")
                    else -> sharedFont
                }
            }
            val offsets = FloatArray(TerminalGlyphLayout.ASCII_COUNT) { 1f }
            TerminalStyleGlyphTable(layout, ids, fonts, offsets)
        }
    }

    private fun emitFrame(
        frame: FrameData,
        tables: Array<TerminalStyleGlyphTable<FakeFont>>,
        recorder: DirectDrawRecorder,
        glyphBatch: GlyphRunBatch = GlyphRunBatch(),
        nonBlankRows: TerminalRowIndexBuffer = TerminalRowIndexBuffer(),
        firstCol: Int = 0,
        firstRow: Int = 0,
        endCol: Int = frame.width.toInt(),
        endRow: Int = frame.height.toInt(),
        cellWidthPx: Float = 10f,
        cellHeightPx: Float = 20f,
        lut: TerminalColorLut = TerminalColorLut(BisonThemes.GruvboxDark),
        predictiveEchoUnderlines: Boolean = true,
    ) {
        emitBatchedTerminalFrame(
            frame = frame,
            firstCol = firstCol,
            firstRow = firstRow,
            endCol = endCol,
            endRow = endRow,
            cellWidthPx = cellWidthPx,
            cellHeightPx = cellHeightPx,
            lut = lut,
            predictiveEchoUnderlines = predictiveEchoUnderlines,
            glyphBatch = glyphBatch,
            nonBlankRows = nonBlankRows,
            drawBackgroundRect = { x, y, w, h, argb ->
                recorder.events.add("pass1:bg")
                recorder.backgrounds.add(EmittedRect(x, y, w, h, argb))
            },
            drawUnderline = { s, e, y, argb ->
                recorder.events.add("pass1:underline")
                recorder.lines.add(EmittedLine("underline", s, e, y, argb))
            },
            drawStrikethrough = { s, e, y, argb ->
                recorder.events.add("pass1:strike")
                recorder.lines.add(EmittedLine("strike", s, e, y, argb))
            },
            drawCurlyUnderline = { s, e, y, argb ->
                recorder.events.add("pass1:curly")
                recorder.lines.add(EmittedLine("curly", s, e, y, argb))
            },
            tableForStyle = { styleIdx -> tables[styleIdx] },
            flushGlyphBatch = { batch, styleIdx, fgArgb, font ->
                recorder.events.add("pass2:batch")
                val glyphs = List(batch.count) { idx ->
                    EmittedGlyph(
                        glyphId = batch.glyphIds[idx],
                        x = batch.positions[idx * 2],
                        y = batch.positions[idx * 2 + 1],
                    )
                }
                recorder.batches.add(EmittedBatch(styleIdx, fgArgb, font, glyphs))
            },
            drawBoxHLine = { _, _, _, _, _ ->
                recorder.events.add("pass2:boxH")
                recorder.boxOps.add("H")
            },
            drawBoxVLine = { _, _, _, _, _ ->
                recorder.events.add("pass2:boxV")
                recorder.boxOps.add("V")
            },
            drawBoxRect = { _, _, _, _, _, _ ->
                recorder.events.add("pass2:boxRect")
                recorder.boxOps.add("R")
            },
            drawFallbackSymbol = { symbol, styleIdx, fgArgb, cellX, cellY ->
                recorder.events.add("pass2:fallback")
                recorder.fallbacks.add(EmittedFallback(symbol, styleIdx, fgArgb, cellX, cellY))
            },
        )
    }

    @Test
    fun blankRowDetectionMatchesVisualEmptinessRules() {
        val cols = 40

        // Default spaces are blank.
        val emptyRow = makeRow(cols)
        assertTrue(isTerminalRowBlank(emptyRow, 0, 0, cols, predictiveEchoUnderlines = true))

        // Bold spaces with default background stay blank.
        val boldSpaceRow = makeRow(cols) { _, c -> c.copy(modifier = CellData.MOD_BOLD) }
        assertTrue(isTerminalRowBlank(boldSpaceRow, 0, 0, cols, predictiveEchoUnderlines = true))

        // Skipped cells do not mark a row visible.
        val skippedRow = makeRow(cols) { col, c ->
            if (col == 5) c.copy(symbol = "X", bg = CellData.indexedColor(1), skip = true) else c
        }
        assertTrue(isTerminalRowBlank(skippedRow, 0, 0, cols, predictiveEchoUnderlines = true))

        // Non-default background marks a row visible.
        val bgRow = makeRow(cols) { col, c -> if (col == 7) c.copy(bg = CellData.indexedColor(2)) else c }
        assertFalse(isTerminalRowBlank(bgRow, 0, 0, cols, predictiveEchoUnderlines = true))

        // Visible decorations on a space mark a row visible.
        val visibleMods = listOf(
            CellData.MOD_REVERSE,
            CellData.MOD_UNDERLINE,
            CellData.MOD_CURLY_UNDERLINE,
            CellData.MOD_STRIKETHROUGH,
        )
        for (mod in visibleMods) {
            val row = makeRow(cols) { col, c -> if (col == 3) c.copy(modifier = mod) else c }
            assertFalse(isTerminalRowBlank(row, 0, 0, cols, predictiveEchoUnderlines = true))
        }

        // Predictive echo underline on a space depends on predictiveEchoUnderlines.
        val echoRow = makeRow(cols) { col, c -> if (col == 2) c.copy(modifier = CellData.MOD_PREDICTED_ECHO) else c }
        assertFalse(isTerminalRowBlank(echoRow, 0, 0, cols, predictiveEchoUnderlines = true))
        assertTrue(isTerminalRowBlank(echoRow, 0, 0, cols, predictiveEchoUnderlines = false))
    }

    @Test
    fun directBatchedGlyphPlacementUsesExactGridCoordinates() {
        val cols = 12
        val cellW = 11.5f
        val cellH = 23.25f
        val tables = buildFakeTables(cellWidthPx = cellW, cellHeightPx = cellH)
        val expectedBaseline = tables[0].layout.baselineInCellPx
        val bgColor = CellData.indexedColor(4)

        val rows = listOf(
            makeRow(cols), // row 0 blank
            makeRow(cols), // row 1 blank
            makeRow(cols, "    hi  yo") { col, cell ->
                if (col in 4..5) cell.copy(bg = bgColor, modifier = CellData.MOD_UNDERLINE) else cell
            },
        )
        val frame = makeFrame(cols, rows)
        val recorder = DirectDrawRecorder()

        emitFrame(
            frame = frame,
            tables = tables,
            recorder = recorder,
            firstCol = 3,
            firstRow = 1,
            endCol = 11,
            endRow = 3,
            cellWidthPx = cellW,
            cellHeightPx = cellH,
        )

        assertEquals(1, recorder.backgrounds.size)
        val bg = recorder.backgrounds[0]
        assertEquals(4 * cellW, bg.x, 1e-4f)
        assertEquals(2 * cellH, bg.y, 1e-4f)
        assertEquals(2 * cellW, bg.width, 1e-4f)
        assertEquals(cellH, bg.height, 1e-4f)

        assertEquals(1, recorder.lines.size)
        val underline = recorder.lines[0]
        assertEquals("underline", underline.kind)
        assertEquals(4 * cellW, underline.startX, 1e-4f)
        assertEquals(6 * cellW, underline.endX, 1e-4f)
        assertEquals(2 * cellH, underline.y, 1e-4f)

        // All 4 ASCII letters on row 2 share one style/color/font and stay in one batch across spaces.
        assertEquals(1, recorder.batches.size)
        val glyphs = recorder.batches[0].glyphs
        assertEquals(4, glyphs.size)
        val expectedCols = listOf(4, 5, 8, 9)
        val expectedChars = listOf('h', 'i', 'y', 'o')
        for (i in expectedCols.indices) {
            assertEquals(100 + (expectedChars[i].code - TerminalGlyphLayout.FIRST_ASCII), glyphs[i].glyphId)
            assertEquals(expectedCols[i] * cellW + 1f, glyphs[i].x, 1e-4f)
            assertEquals(2 * cellH + expectedBaseline, glyphs[i].y, 1e-4f)
        }
    }

    @Test
    fun backspaceReductionEmitsAllRemainingGlyphsOnEveryFrame() {
        val cols = 20
        val tables = buildFakeTables()
        val batch = GlyphRunBatch()
        val rowBuffer = TerminalRowIndexBuffer()
        val recorder = DirectDrawRecorder()

        // Simulate type forward then backspace back to a prior line content.
        val sequence = listOf("abcde", "abcdef", "abcde", "abcd", "abc", "abcd", "abcde")
        for (text in sequence) {
            recorder.reset()
            val frame = makeFrame(cols, listOf(makeRow(cols, text)))
            emitFrame(
                frame = frame,
                tables = tables,
                recorder = recorder,
                glyphBatch = batch,
                nonBlankRows = rowBuffer,
            )

            assertEquals(1, recorder.batches.size, "text='$text'")
            val glyphs = recorder.batches[0].glyphs
            assertEquals(text.length, glyphs.size, "text='$text'")
            for (i in text.indices) {
                val expectedId = 100 + (text[i].code - TerminalGlyphLayout.FIRST_ASCII)
                assertEquals(expectedId, glyphs[i].glyphId, "text='$text' index=$i")
                assertEquals(i * 10f + 1f, glyphs[i].x, 1e-4f)
                assertEquals(tables[0].layout.baselineInCellPx, glyphs[i].y, 1e-4f)
            }
        }
    }

    @Test
    fun identicalRowsInOneFrameEmitIndependentRowCoordinates() {
        val cols = 16
        val cellH = 20f
        val tables = buildFakeTables(cellWidthPx = 10f, cellHeightPx = cellH)
        val expectedBaseline = tables[0].layout.baselineInCellPx
        val divider = "----------------"

        val rows = listOf(
            makeRow(cols, divider),
            makeRow(cols),
            makeRow(cols, divider),
            makeRow(cols, divider),
            makeRow(cols),
            makeRow(cols, divider),
        )
        val frame = makeFrame(cols, rows)
        val recorder = DirectDrawRecorder()

        emitFrame(frame = frame, tables = tables, recorder = recorder)

        val expectedRows = listOf(0, 2, 3, 5)
        assertEquals(expectedRows.size, recorder.batches.size)
        for (idx in expectedRows.indices) {
            val row = expectedRows[idx]
            val batch = recorder.batches[idx]
            assertEquals(divider.length, batch.glyphs.size)
            for (col in divider.indices) {
                assertEquals(col * 10f + 1f, batch.glyphs[col].x, 1e-4f)
                assertEquals(row * cellH + expectedBaseline, batch.glyphs[col].y, 1e-4f)
            }
        }
    }

    @Test
    fun styleColorFontBoxAndFallbackChangesFlushBatchesCleanly() {
        val cols = 16
        val lut = TerminalColorLut(BisonThemes.GruvboxDark)
        // Use distinct Font objects that compare equal to verify value-equality batch runs.
        val tables = buildFakeTables(
            distinctFontPerChar = true,
            zeroGlyphForChar = 'Z',
            altFontForChar = 'Q',
        )
        val redFg = CellData.indexedColor(1)
        val row = MutableList(cols) { CellData.EMPTY }
        // Cols 0..1: normal ASCII ("ab") -> batch 0
        row[0] = CellData(symbol = "a")
        row[1] = CellData(symbol = "b")
        // Col 2: alternate font ('Q') -> batch 1
        row[2] = CellData(symbol = "Q")
        // Col 3: bold ASCII ('c') -> batch 2
        row[3] = CellData(symbol = "c", modifier = CellData.MOD_BOLD)
        // Col 4: bold red ASCII ('d') -> batch 3
        row[4] = CellData(symbol = "d", fg = redFg, modifier = CellData.MOD_BOLD)
        // Col 5: box horizontal line -> flushes batch 3 and draws box op
        row[5] = CellData(symbol = "\u2500")
        // Col 6: normal ASCII ('e') -> batch 4
        row[6] = CellData(symbol = "e")
        // Col 7: unmapped glyphId == 0 ('Z') -> flushes batch 4 and falls back
        row[7] = CellData(symbol = "Z")
        // Col 8: box quadrant U+2598 (unhandled by box emitter) -> falls back
        row[8] = CellData(symbol = "\u2598")
        // Col 9..10: wide CJK + skipped second cell -> 1 fallback at col 9, skip col 10
        row[9] = CellData(symbol = "\u4E2D")
        row[10] = CellData(symbol = " ", skip = true)
        // Col 11..12: emoji + skipped second cell -> 1 fallback at col 11, skip col 12
        row[11] = CellData(symbol = "\uD83D\uDE80")
        row[12] = CellData(symbol = " ", skip = true)
        // Col 13: italic ASCII ('f') -> batch 5
        row[13] = CellData(symbol = "f", modifier = CellData.MOD_ITALIC)

        val frame = makeFrame(cols, listOf(row))
        val recorder = DirectDrawRecorder()

        emitFrame(frame = frame, tables = tables, recorder = recorder, lut = lut)

        assertEquals(6, recorder.batches.size)
        assertEquals(2, recorder.batches[0].glyphs.size)
        assertEquals(0, recorder.batches[0].styleIdx)
        assertEquals(FakeFont("mono-0"), recorder.batches[0].font)

        assertEquals(1, recorder.batches[1].glyphs.size)
        assertEquals(FakeFont("alt-0"), recorder.batches[1].font)

        assertEquals(1, recorder.batches[2].glyphs.size)
        assertEquals(1, recorder.batches[2].styleIdx)
        assertEquals(lut.defaultFgArgb, recorder.batches[2].fgArgb)

        assertEquals(1, recorder.batches[3].glyphs.size)
        assertEquals(1, recorder.batches[3].styleIdx)
        assertEquals(lut.resolveForegroundArgb(redFg, isDim = false), recorder.batches[3].fgArgb)

        assertEquals(1, recorder.batches[4].glyphs.size)
        assertEquals(0, recorder.batches[4].styleIdx)

        assertEquals(1, recorder.batches[5].glyphs.size)
        assertEquals(2, recorder.batches[5].styleIdx)

        assertEquals(listOf("H"), recorder.boxOps)
        assertEquals(listOf("Z", "\u2598", "\u4E2D", "\uD83D\uDE80"), recorder.fallbacks.map { it.symbol })
        assertEquals(listOf(70f, 80f, 90f, 110f), recorder.fallbacks.map { it.cellX })
        assertEquals(listOf(0f, 0f, 0f, 0f), recorder.fallbacks.map { it.cellY })
        assertEquals(listOf(0, 0, 0, 0), recorder.fallbacks.map { it.styleIdx })
    }

    @Test
    fun pass1BackgroundsAndDecorationsEmitBeforePass2GlyphsAcrossAllRows() {
        val cols = 10
        val tables = buildFakeTables()
        val bg = CellData.indexedColor(2)
        val rows = listOf(
            makeRow(cols, "row0") { col, cell -> if (col == 0) cell.copy(bg = bg) else cell },
            makeRow(cols, "row1") { col, cell ->
                if (col == 1) cell.copy(bg = bg, modifier = CellData.MOD_CURLY_UNDERLINE) else cell
            },
            makeRow(cols, "row2") { col, cell ->
                if (col == 2) cell.copy(bg = bg, modifier = CellData.MOD_STRIKETHROUGH) else cell
            },
        )
        val frame = makeFrame(cols, rows)
        val recorder = DirectDrawRecorder()

        emitFrame(frame = frame, tables = tables, recorder = recorder)

        val lastPass1 = recorder.events.indexOfLast { it.startsWith("pass1:") }
        val firstPass2 = recorder.events.indexOfFirst { it.startsWith("pass2:") }
        assertTrue(lastPass1 >= 0, "Expected Pass 1 events")
        assertTrue(firstPass2 > lastPass1, "All Pass 1 events must finish before Pass 2: ${recorder.events}")
    }

    @Test
    fun reverseAndDimApplyExpectedColorsInPass1AndPass2() {
        val cols = 4
        val lut = TerminalColorLut(BisonThemes.CatppuccinMocha)
        val tables = buildFakeTables()
        val fgEnc = CellData.indexedColor(3)
        val bgEnc = CellData.rgbColor(32, 64, 96)
        val revDimMod = (CellData.MOD_REVERSE.toInt() or CellData.MOD_DIM.toInt() or CellData.MOD_UNDERLINE.toInt()).toUShort()

        val row = MutableList(cols) { CellData.EMPTY }
        row[0] = CellData(symbol = "X", fg = fgEnc, bg = bgEnc, modifier = revDimMod)
        val frame = makeFrame(cols, listOf(row))
        val recorder = DirectDrawRecorder()

        emitFrame(frame = frame, tables = tables, recorder = recorder, lut = lut)

        val expectedEffectiveBg = lut.resolveForegroundArgb(fgEnc, isDim = true)
        val expectedEffectiveFg = lut.resolveBackgroundArgb(bgEnc)

        assertEquals(1, recorder.backgrounds.size)
        assertEquals(expectedEffectiveBg, recorder.backgrounds[0].argb)
        assertEquals(1, recorder.lines.size)
        assertEquals(expectedEffectiveFg, recorder.lines[0].argb)
        assertEquals(1, recorder.batches.size)
        assertEquals(expectedEffectiveFg, recorder.batches[0].fgArgb)
    }
}
