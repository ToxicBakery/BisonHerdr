package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.graphics.Color
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Deterministic microbenchmarks for a dense 200x60 (12,000-cell) terminal frame, a 2-row
 * incremental update, and a 1-line vertical scroll.
 */
class TerminalRendererBenchmarkTest {

    private val legacyCubeSteps = intArrayOf(0, 95, 135, 175, 215, 255)

    private fun legacyResolveFg(encoded: UInt, palette: BisonThemePalette, isDim: Boolean): Color {
        val base = when (encoded and 0xFF000000u) {
            0x00000000u -> palette.text
            0x02000000u -> Color(
                ((encoded shr 16) and 0xFFu).toInt(),
                ((encoded shr 8) and 0xFFu).toInt(),
                (encoded and 0xFFu).toInt(),
            )
            0x01000000u -> {
                val idx = (encoded and 0xFFu).toInt().coerceIn(0, 255)
                when {
                    idx < 16 -> TerminalColorResolver.decodeIndexed256(idx, palette)
                    idx < 232 -> {
                        val c = idx - 16
                        Color(legacyCubeSteps[(c / 36) % 6], legacyCubeSteps[(c / 6) % 6], legacyCubeSteps[c % 6])
                    }
                    else -> {
                        val g = (8 + (idx - 232) * 10).coerceIn(0, 255)
                        Color(g, g, g)
                    }
                }
            }
            else -> palette.text
        }
        return if (isDim) base.copy(alpha = 0.62f) else base
    }

    private fun buildDenseFrame(cols: Int = 200, rows: Int = 60, seed: Int = 0): FrameData {
        val asciiSpan = TerminalGlyphLayout.ASCII_COUNT
        val cells = MutableList(cols * rows) { idx ->
            val r = idx / cols
            val c = idx % cols
            val ch = (TerminalGlyphLayout.FIRST_ASCII + ((c + r * 7 + seed) % asciiSpan)).toChar()
            val fg = when ((r + c / 12) % 4) {
                0 -> CellData.DEFAULT_COLOR
                1 -> CellData.indexedColor((16 + (r * 3 + c / 8)) % 256)
                2 -> CellData.rgbColor((c * 3) and 0xFF, (r * 4) and 0xFF, 200)
                else -> CellData.indexedColor((c / 10) % 16)
            }
            val bg = if (r % 10 == 0) CellData.indexedColor(236) else CellData.DEFAULT_COLOR
            val mod: UShort = when {
                c % 17 == 0 -> CellData.MOD_BOLD
                c % 23 == 0 -> CellData.MOD_DIM
                c % 29 == 0 -> CellData.MOD_ITALIC
                else -> 0u
            }
            CellData(symbol = ch.toString(), fg = fg, bg = bg, modifier = mod)
        }
        return FrameData(width = cols.toUShort(), height = rows.toUShort(), cells = cells)
    }

    @Test
    fun dense12000CellColorResolutionAndDirtyRowBenchmark() {
        val cols = 200
        val rows = 60
        val palette = BisonThemes.GruvboxDark
        val frame = buildDenseFrame(cols = cols, rows = rows, seed = 1)
        val cells = frame.cells
        val lut = TerminalColorLut(palette)
        val clock = TimeSource.Monotonic

        // Warm up JIT.
        var sink = 0L
        repeat(5) {
            for (i in cells.indices) {
                val cell = cells[i]
                sink += legacyResolveFg(cell.fg, palette, cell.isDim).value.toLong()
                sink += lut.resolveForegroundArgb(cell.fg, cell.isDim).toLong()
            }
        }

        val colorIters = 40
        val legacyMark = clock.markNow()
        repeat(colorIters) {
            for (row in 0 until rows) {
                for (col in 0 until cols) {
                    val cell = frame.cellAt(col, row) ?: continue
                    sink += legacyResolveFg(cell.fg, palette, cell.isDim).value.toLong()
                }
            }
        }
        val legacyColorUs = legacyMark.elapsedNow().inWholeMicroseconds

        val lutMark = clock.markNow()
        repeat(colorIters) {
            for (row in 0 until rows) {
                val rowBase = row * cols
                var lastFg = 0u
                var lastDim = false
                var lastArgb = lut.defaultFgArgb
                var valid = false
                for (col in 0 until cols) {
                    val cell = cells[rowBase + col]
                    val dim = cell.isDim
                    val argb = if (valid && cell.fg == lastFg && dim == lastDim) {
                        lastArgb
                    } else {
                        val resolved = lut.resolveForegroundArgb(cell.fg, dim)
                        lastFg = cell.fg
                        lastDim = dim
                        lastArgb = resolved
                        valid = true
                        resolved
                    }
                    sink += argb.toLong()
                }
            }
        }
        val lutColorUs = lutMark.elapsedNow().inWholeMicroseconds

        // Benchmark dirty-row cache + batched glyph run assembly on 200x60 = 12,000 cells.
        val layout = TerminalGlyphLayout(
            cellWidthPx = 10f,
            cellHeightPx = 20f,
            ascentPx = -15f,
            descentPx = 4f,
        )
        val batch = GlyphRunBatch(cols)
        val fp = RowFingerprintScratch()
        val rowCache = TerminalRowCache<IntArray>(createEntry = { IntArray(1) })

        fun assembleRow(rowCells: List<CellData>, rowBase: Int): Int {
            batch.clear()
            var glyphs = 0
            for (col in 0 until cols) {
                val cell = rowCells[rowBase + col]
                if (cell.skip) continue
                val code = cell.symbol[0].code
                if (code in TerminalGlyphLayout.FIRST_ASCII..TerminalGlyphLayout.LAST_ASCII) {
                    layout.appendGlyph(
                        batch = batch,
                        glyphId = code - TerminalGlyphLayout.FIRST_ASCII,
                        originX = 0f,
                        originY = 0f,
                        colOffset = col,
                        glyphOffsetX = 0.5f,
                    )
                    glyphs++
                }
            }
            return glyphs
        }

        // Full-frame cold pass (60 rows miss).
        val fullMark = clock.markNow()
        rowCache.beginFrame(0, cols, 10f, 20f, 12f, 2f, 1f, palette, true, rows)
        var totalSprites = 0
        for (row in 0 until rows) {
            val rowBase = row * cols
            computeRowFingerprint(cells, rowBase, 0, cols, predictiveEchoUnderlines = true, out = fp)
            val entry = rowCache.acquire(fp.hashA, fp.hashB) { holder ->
                holder[0] = assembleRow(cells, rowBase)
            }
            totalSprites += entry[0]
        }
        val coldFrameUs = fullMark.elapsedNow().inWholeMicroseconds
        assertEquals(cols * rows, totalSprites)
        assertEquals(0L, rowCache.cacheHits)
        assertEquals(rows.toLong(), rowCache.cacheMisses)

        // 2-row incremental update (rows 58 and 59 change).
        val updatedCells = cells.toMutableList()
        for (col in 0 until cols) {
            updatedCells[58 * cols + col] = updatedCells[58 * cols + col].copy(symbol = "Z")
            updatedCells[59 * cols + col] = updatedCells[59 * cols + col].copy(fg = CellData.rgbColor(255, 128, 0))
        }
        rowCache.resetMetrics()
        val incMark = clock.markNow()
        rowCache.beginFrame(0, cols, 10f, 20f, 12f, 2f, 1f, palette, true, rows)
        for (row in 0 until rows) {
            val rowBase = row * cols
            computeRowFingerprint(updatedCells, rowBase, 0, cols, predictiveEchoUnderlines = true, out = fp)
            val entry = rowCache.acquire(fp.hashA, fp.hashB) { holder ->
                holder[0] = assembleRow(updatedCells, rowBase)
            }
            sink += entry[0]
        }
        val incremental2RowUs = incMark.elapsedNow().inWholeMicroseconds
        assertEquals((rows - 2).toLong(), rowCache.cacheHits)
        assertEquals(2L, rowCache.cacheMisses)

        // 1-line full-screen scroll (rows 1..59 shift to 0..58, 1 new row at 59).
        val scrolledCells = MutableList(cols * rows) { idx ->
            val r = idx / cols
            val c = idx % cols
            if (r < rows - 1) {
                updatedCells[(r + 1) * cols + c]
            } else {
                CellData(symbol = "+", fg = CellData.indexedColor(42))
            }
        }
        rowCache.resetMetrics()
        val scrollMark = clock.markNow()
        rowCache.beginFrame(0, cols, 10f, 20f, 12f, 2f, 1f, palette, true, rows)
        for (row in 0 until rows) {
            val rowBase = row * cols
            computeRowFingerprint(scrolledCells, rowBase, 0, cols, predictiveEchoUnderlines = true, out = fp)
            val entry = rowCache.acquire(fp.hashA, fp.hashB) { holder ->
                holder[0] = assembleRow(scrolledCells, rowBase)
            }
            sink += entry[0]
        }
        val scroll1LineUs = scrollMark.elapsedNow().inWholeMicroseconds
        assertEquals((rows - 1).toLong(), rowCache.cacheHits)
        assertEquals(1L, rowCache.cacheMisses)

        println(
            "TerminalRendererBenchmark (200x60=12000 cells): " +
                "colorLegacy=${legacyColorUs}us colorLut=${lutColorUs}us " +
                "coldFrame=${coldFrameUs}us inc2Row=${incremental2RowUs}us scroll1Line=${scroll1LineUs}us sink=$sink",
        )
        assertTrue(sink != 0L)
    }
}
