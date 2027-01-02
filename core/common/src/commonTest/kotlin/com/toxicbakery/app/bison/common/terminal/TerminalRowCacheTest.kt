package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.protocol.CellData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TerminalRowCacheTest {

    private fun makeRow(cols: Int, text: String = "", cellTransform: (Int, CellData) -> CellData = { _, c -> c }): MutableList<CellData> {
        return MutableList(cols) { col ->
            val sym = if (col < text.length) text[col].toString() else " "
            cellTransform(col, CellData(symbol = sym))
        }
    }

    @Test
    fun fingerprintChangesOnAnySingleCellDifference() {
        val cols = 80
        val baseRow = makeRow(cols, "hello world from bison-herdr")
        val baseFp = RowFingerprintScratch()
        computeRowFingerprint(baseRow, rowBase = 0, firstCol = 0, rowEndCol = cols, predictiveEchoUnderlines = true, out = baseFp)
        assertFalse(baseFp.isBlank)

        fun assertDifferent(mutated: List<CellData>, label: String, echo: Boolean = true) {
            val fp = RowFingerprintScratch()
            computeRowFingerprint(mutated, rowBase = 0, firstCol = 0, rowEndCol = cols, predictiveEchoUnderlines = echo, out = fp)
            assertTrue(
                fp.hashA != baseFp.hashA || fp.hashB != baseFp.hashB,
                "Expected different fingerprint for: $label",
            )
        }

        // Single symbol change
        val diffSymbol = baseRow.toMutableList().apply { this[4] = this[4].copy(symbol = "X") }
        assertDifferent(diffSymbol, "symbol")

        // Multi-codepoint emoji symbol change
        val diffEmoji = baseRow.toMutableList().apply { this[4] = this[4].copy(symbol = "\uD83D\uDE80") }
        assertDifferent(diffEmoji, "emoji")

        // Foreground color change
        val diffFg = baseRow.toMutableList().apply { this[0] = this[0].copy(fg = CellData.indexedColor(196)) }
        assertDifferent(diffFg, "fg")

        // Background color change
        val diffBg = baseRow.toMutableList().apply { this[0] = this[0].copy(bg = CellData.rgbColor(10, 20, 30)) }
        assertDifferent(diffBg, "bg")

        // Skip flag change
        val diffSkip = baseRow.toMutableList().apply { this[10] = this[10].copy(skip = true) }
        assertDifferent(diffSkip, "skip")

        // Each modifier bit
        val modifiers = listOf(
            CellData.MOD_BOLD,
            CellData.MOD_DIM,
            CellData.MOD_ITALIC,
            CellData.MOD_UNDERLINE,
            CellData.MOD_CURLY_UNDERLINE,
            CellData.MOD_REVERSE,
            CellData.MOD_STRIKETHROUGH,
            CellData.MOD_PREDICTED_ECHO,
        )
        for (mod in modifiers) {
            val diffMod = baseRow.toMutableList().apply { this[3] = this[3].copy(modifier = mod) }
            assertDifferent(diffMod, "modifier=$mod")
        }

        // Shifted column position
        val shifted = makeRow(cols, " hello world from bison-herdr")
        assertDifferent(shifted, "column shift")

        // Predictive echo toggle
        assertDifferent(baseRow, "predictiveEchoUnderlines=false", echo = false)
    }

    @Test
    fun blankRowDetectionMatchesVisualEmptinessRules() {
        val cols = 40
        val fp = RowFingerprintScratch()

        // Default spaces are blank.
        val emptyRow = makeRow(cols)
        computeRowFingerprint(emptyRow, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
        assertTrue(fp.isBlank)
        assertTrue(isTerminalRowBlank(emptyRow, 0, 0, cols, predictiveEchoUnderlines = true))

        // Bold/italic spaces with default background remain blank.
        val boldSpaceRow = makeRow(cols) { _, c -> c.copy(modifier = CellData.MOD_BOLD) }
        computeRowFingerprint(boldSpaceRow, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
        assertTrue(fp.isBlank)

        // Skipped cells do not mark a row non-blank.
        val skippedRow = makeRow(cols) { col, c ->
            if (col == 5) c.copy(symbol = "X", bg = CellData.indexedColor(1), skip = true) else c
        }
        computeRowFingerprint(skippedRow, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
        assertTrue(fp.isBlank)

        // Non-default background marks row non-blank.
        val bgRow = makeRow(cols) { col, c -> if (col == 7) c.copy(bg = CellData.indexedColor(2)) else c }
        computeRowFingerprint(bgRow, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
        assertFalse(fp.isBlank)

        // Visible decorations on space mark row non-blank.
        val visibleMods = listOf(
            CellData.MOD_REVERSE,
            CellData.MOD_UNDERLINE,
            CellData.MOD_CURLY_UNDERLINE,
            CellData.MOD_STRIKETHROUGH,
        )
        for (mod in visibleMods) {
            val row = makeRow(cols) { col, c -> if (col == 3) c.copy(modifier = mod) else c }
            computeRowFingerprint(row, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
            assertFalse(fp.isBlank, "Expected non-blank for modifier=$mod")
            assertFalse(isTerminalRowBlank(row, 0, 0, cols, predictiveEchoUnderlines = true))
        }

        // Predictive echo underline on space depends on predictiveEchoUnderlines flag.
        val echoRow = makeRow(cols) { col, c -> if (col == 2) c.copy(modifier = CellData.MOD_PREDICTED_ECHO) else c }
        computeRowFingerprint(echoRow, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
        assertFalse(fp.isBlank)
        computeRowFingerprint(echoRow, 0, 0, cols, predictiveEchoUnderlines = false, out = fp)
        assertTrue(fp.isBlank)
    }

    @Test
    fun unchangedRowsHitCacheAndSingleRowEditInvalidatesOnlyThatRow() {
        val cols = 60
        val rows = 30
        val grid = MutableList(rows) { r -> makeRow(cols, "row-$r content here") }
        val fp = RowFingerprintScratch()

        var createdCount = 0
        var recordCount = 0
        val cache = TerminalRowCache<IntArray>(
            createEntry = {
                createdCount++
                IntArray(1)
            },
        )

        fun renderFrame(): List<IntArray> {
            cache.beginFrame(
                firstCol = 0,
                endCol = cols,
                cellWidthPx = 12f,
                cellHeightPx = 24f,
                renderFontSizeSp = 13f,
                density = 2f,
                fontScale = 1f,
                palette = BisonThemes.GruvboxDark,
                predictiveEchoUnderlines = true,
                visibleRows = rows,
            )
            return List(rows) { r ->
                computeRowFingerprint(grid[r], 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
                cache.acquire(fp.hashA, fp.hashB) { entry ->
                    recordCount++
                    entry[0] = recordCount
                }
            }
        }

        // Frame 1: all 30 rows miss and record.
        val frame1Nodes = renderFrame()
        assertEquals(0L, cache.cacheHits)
        assertEquals(30L, cache.cacheMisses)
        assertEquals(30, createdCount)
        assertEquals(30, recordCount)

        // Frame 2: identical frame gets 30 hits and 0 misses.
        val frame2Nodes = renderFrame()
        assertEquals(30L, cache.cacheHits)
        assertEquals(30L, cache.cacheMisses)
        assertEquals(30, recordCount)
        for (r in 0 until rows) {
            assertSame(frame1Nodes[r], frame2Nodes[r])
        }

        // Frame 3: edit 1 cell on row 12 -> 29 hits, 1 miss!
        grid[12][5] = grid[12][5].copy(fg = CellData.indexedColor(9))
        val frame3Nodes = renderFrame()
        assertEquals(59L, cache.cacheHits)
        assertEquals(31L, cache.cacheMisses)
        assertEquals(31, recordCount)
        for (r in 0 until rows) {
            if (r == 12) {
                assertNotEquals(frame2Nodes[r], frame3Nodes[r])
            } else {
                assertSame(frame2Nodes[r], frame3Nodes[r])
            }
        }

        // Frame 4: vertical 1-line scroll (rows 1..29 shift up to 0..28, new row at 29) -> 29 hits, 1 miss!
        val scrolled = MutableList(rows) { r ->
            if (r < rows - 1) grid[r + 1] else makeRow(cols, "brand-new-bottom-line")
        }
        grid.clear()
        grid.addAll(scrolled)
        val frame4Nodes = renderFrame()
        assertEquals(88L, cache.cacheHits)
        assertEquals(32L, cache.cacheMisses)
        for (r in 0 until rows - 1) {
            assertSame(frame3Nodes[r + 1], frame4Nodes[r])
        }
    }

    @Test
    fun globalConfigChangesInvalidateAllRowsAndReusePooledEntries() {
        val cols = 40
        val rows = 10
        val grid = List(rows) { r -> makeRow(cols, "line $r") }
        val fp = RowFingerprintScratch()

        var createdCount = 0
        var resetCount = 0
        val cache = TerminalRowCache<StringBuilder>(
            createEntry = {
                createdCount++
                StringBuilder()
            },
            resetEntry = {
                resetCount++
                it.setLength(0)
            },
        )

        fun render(
            firstCol: Int = 0,
            endCol: Int = cols,
            cellW: Float = 10f,
            cellH: Float = 20f,
            fontSp: Float = 13f,
            density: Float = 2f,
            fontScale: Float = 1f,
            palette: com.toxicbakery.app.bison.common.theme.BisonThemePalette = BisonThemes.GruvboxDark,
            echo: Boolean = true,
        ) {
            cache.beginFrame(firstCol, endCol, cellW, cellH, fontSp, density, fontScale, palette, echo, rows)
            for (r in 0 until rows) {
                computeRowFingerprint(grid[r], 0, firstCol, endCol, echo, fp)
                cache.acquire(fp.hashA, fp.hashB) { it.append(r) }
            }
        }

        render()
        assertEquals(1L, cache.fullInvalidations)
        assertEquals(10, createdCount)

        // Palette change triggers full invalidation and reuses the 10 pooled entries.
        render(palette = BisonThemes.TokyoNight)
        assertEquals(2L, cache.fullInvalidations)
        assertEquals(10, createdCount)
        assertEquals(10, resetCount)

        // Font size change
        render(palette = BisonThemes.TokyoNight, fontSp = 15f)
        assertEquals(3L, cache.fullInvalidations)

        // Cell size change
        render(palette = BisonThemes.TokyoNight, fontSp = 15f, cellW = 11f)
        assertEquals(4L, cache.fullInvalidations)

        // Predictive echo toggle
        render(palette = BisonThemes.TokyoNight, fontSp = 15f, cellW = 11f, echo = false)
        assertEquals(5L, cache.fullInvalidations)

        // Visible column slice change
        render(firstCol = 2, endCol = 38, palette = BisonThemes.TokyoNight, fontSp = 15f, cellW = 11f, echo = false)
        assertEquals(6L, cache.fullInvalidations)

        // No extra pool objects were allocated across all 6 full invalidations.
        assertEquals(10, createdCount)

        cache.dispose()
        assertEquals(0, cache.cachedRowCount)
    }

    @Test
    fun lruEvictionAndDuplicateRowsKeepHashTableConsistent() {
        val cols = 20
        val rows = 20
        val fp = RowFingerprintScratch()
        val cache = TerminalRowCache<IntArray>(createEntry = { IntArray(1) })

        // Push 20 frames x 20 unique rows = 400 unique rows through the 128-entry pool.
        for (frameIdx in 0 until 20) {
            cache.beginFrame(
                firstCol = 0,
                endCol = cols,
                cellWidthPx = 10f,
                cellHeightPx = 20f,
                renderFontSizeSp = 12f,
                density = 2f,
                fontScale = 1f,
                palette = BisonThemes.GruvboxDark,
                predictiveEchoUnderlines = true,
                visibleRows = rows,
            )
            val entries = ArrayList<IntArray>(rows)
            for (r in 0 until rows) {
                val label = if (r < 4) "duplicate-separator" else "f$frameIdx-r$r"
                val row = makeRow(cols, label)
                computeRowFingerprint(row, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
                val entry = cache.acquire(fp.hashA, fp.hashB) { it[0] = frameIdx * 100 + r }
                entries.add(entry)
            }
            // All 4 duplicate separator rows share the exact same cached entry.
            assertSame(entries[0], entries[1])
            assertSame(entries[0], entries[2])
            assertSame(entries[0], entries[3])

            // Verify every row from this frame hits immediately on replay.
            val missesBefore = cache.cacheMisses
            for (r in 0 until rows) {
                val label = if (r < 4) "duplicate-separator" else "f$frameIdx-r$r"
                val row = makeRow(cols, label)
                computeRowFingerprint(row, 0, 0, cols, predictiveEchoUnderlines = true, out = fp)
                val replayed = cache.acquire(fp.hashA, fp.hashB) { it[0] = -1 }
                assertSame(entries[r], replayed)
            }
            assertEquals(missesBefore, cache.cacheMisses)
        }

        assertTrue(cache.evictions > 0L, "Expected LRU evictions after 400 unique rows")
    }
}
