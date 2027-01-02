package com.toxicbakery.app.bison.common.terminal

import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalGlyphLayoutTest {

    @Test
    fun glyphPlacementHasZeroDriftAcross300ColumnsForIntegerAndFractionalCells() {
        val configs = listOf(
            // Integer cell (scale = 1.0)
            TerminalGlyphLayout(
                cellWidthPx = 12f,
                cellHeightPx = 24f,
                ascentPx = -19f,
                descentPx = 5f,
            ),
            // Fractional cell (scale < 1.0)
            TerminalGlyphLayout(
                cellWidthPx = 11.37f,
                cellHeightPx = 22.83f,
                ascentPx = -17.2f,
                descentPx = 4.9f,
            ),
        )

        val originX = 18.5f
        val originY = 45.25f

        for (layout in configs) {
            val batch = GlyphRunBatch(initialCapacity = 32)
            for (col in 0 until 300) {
                val glyphIndex = col % TerminalGlyphLayout.ASCII_COUNT
                val glyphId = 100 + glyphIndex
                val advance = layout.cellWidthPx * (0.7f + (glyphIndex % 5) * 0.1f)
                val offsetX = layout.centeredOffsetX(advance)

                layout.appendGlyph(
                    batch = batch,
                    glyphId = glyphId,
                    originX = originX,
                    originY = originY,
                    colOffset = col,
                    glyphOffsetX = offsetX,
                )

                assertEquals(glyphId, batch.glyphIds[col])
                val posBase = col * 2
                val actualX = batch.positions[posBase]
                val actualY = batch.positions[posBase + 1]

                val expectedX = originX + col * layout.cellWidthPx + max(0f, (layout.cellWidthPx - advance) * 0.5f)
                val expectedY = originY + layout.baselineInCellPx
                assertEquals(expectedX, actualX, 1e-3f, "X drift at col=$col")
                assertEquals(expectedY, actualY, 1e-3f, "Y drift at col=$col")
            }
            assertEquals(300, batch.count)
            batch.clear()
            assertEquals(0, batch.count)
        }
    }

    @Test
    fun centeredOffsetXNeverGoesNegativeForWideGlyphs() {
        val layout = TerminalGlyphLayout(
            cellWidthPx = 10f,
            cellHeightPx = 20f,
            ascentPx = -15f,
            descentPx = 4f,
        )
        assertEquals(2f, layout.centeredOffsetX(6f), 1e-4f)
        assertEquals(0f, layout.centeredOffsetX(10f), 1e-4f)
        assertEquals(0f, layout.centeredOffsetX(14f), 1e-4f)
    }

    @Test
    fun baselineCentersGlyphBoxVerticallyInCell() {
        val layout = TerminalGlyphLayout(
            cellWidthPx = 12f,
            cellHeightPx = 24f,
            ascentPx = -16f,
            descentPx = 4f,
        )
        // Glyph box height = 20px, centered in 24px cell -> top at 2px, baseline at 2 - (-16) = 18px, bottom at 22px.
        assertEquals(18f, layout.baselineInCellPx, 1e-4f)
        assertEquals(2f, layout.baselineInCellPx + layout.ascentPx, 1e-4f)
        assertEquals(22f, layout.baselineInCellPx + layout.descentPx, 1e-4f)
        assertEquals(
            layout.baselineInCellPx,
            TerminalGlyphLayout.baselineInCell(cellHeightPx = 24f, ascentPx = -16f, descentPx = 4f),
            1e-4f,
        )
    }

    @Test
    fun rowIndexBufferGrowsAndClearsWithoutLosingValues() {
        val buffer = TerminalRowIndexBuffer(initialCapacity = 4)
        for (row in 0 until 20) {
            buffer.add(row * 2)
        }
        assertEquals(20, buffer.count)
        for (i in 0 until 20) {
            assertEquals(i * 2, buffer.rows[i])
        }
        buffer.clear()
        assertEquals(0, buffer.count)
    }

    @Test
    fun boxAndBlockElementsEmitExpectedPrimitivesAndFallbackForQuadrants() {
        val handledCodes = listOf(
            0x2500, // light horizontal
            0x2501, // heavy horizontal
            0x2502, // light vertical
            0x250C, // top-left corner
            0x2510, // top-right corner
            0x2514, // bottom-left corner
            0x2518, // bottom-right corner
            0x251C, // left tee
            0x2524, // right tee
            0x252C, // top tee
            0x2534, // bottom tee
            0x253C, // cross
            0x2580, // upper half block
            0x2584, // lower half block
            0x2588, // full block
            0x258C, // left half block
            0x2590, // right half block
            0x2591, // light shade
            0x2592, // medium shade
            0x2593, // dark shade
        )

        for (code in handledCodes) {
            var primitives = 0
            val handled = emitBoxOrBlockElement(
                code = code,
                cellX = 10f,
                cellY = 20f,
                cellWidth = 12f,
                cellHeight = 24f,
                isBold = false,
                drawHLine = { _, _, _, _ -> primitives++ },
                drawVLine = { _, _, _, _ -> primitives++ },
                drawRect = { _, _, _, _, _ -> primitives++ },
            )
            assertTrue(handled, "Expected box/block code U+${code.toString(16)} to be handled")
            assertTrue(primitives > 0, "Expected at least one primitive for U+${code.toString(16)}")
        }

        // Verify shade alpha overrides.
        val shadeAlphas = mutableListOf<Float>()
        for (code in 0x2591..0x2593) {
            emitBoxOrBlockElement(
                code = code,
                cellX = 0f,
                cellY = 0f,
                cellWidth = 10f,
                cellHeight = 20f,
                isBold = false,
                drawHLine = { _, _, _, _ -> },
                drawVLine = { _, _, _, _ -> },
                drawRect = { _, _, _, _, alpha -> shadeAlphas.add(alpha) },
            )
        }
        assertEquals(listOf(0.25f, 0.50f, 0.75f), shadeAlphas)

        // Heavy box character uses thicker stroke than light box character.
        var lightStroke = 0f
        var heavyStroke = 0f
        emitBoxOrBlockElement(0x2500, 0f, 0f, 10f, 20f, isBold = false, { _, _, _, s -> lightStroke = s }, { _, _, _, _ -> }, { _, _, _, _, _ -> })
        emitBoxOrBlockElement(0x2501, 0f, 0f, 10f, 20f, isBold = false, { _, _, _, s -> heavyStroke = s }, { _, _, _, _ -> }, { _, _, _, _, _ -> })
        assertTrue(heavyStroke > lightStroke)

        // Quadrant characters (0x2596..0x259F) fall back to text.
        val quadrantHandled = emitBoxOrBlockElement(
            code = 0x2598,
            cellX = 0f,
            cellY = 0f,
            cellWidth = 10f,
            cellHeight = 20f,
            isBold = false,
            drawHLine = { _, _, _, _ -> },
            drawVLine = { _, _, _, _ -> },
            drawRect = { _, _, _, _, _ -> },
        )
        assertFalse(quadrantHandled)
    }
}
