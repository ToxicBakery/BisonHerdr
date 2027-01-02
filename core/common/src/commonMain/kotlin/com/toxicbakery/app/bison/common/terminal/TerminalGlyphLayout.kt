package com.toxicbakery.app.bison.common.terminal

import kotlin.math.max

/**
 * Pure geometry layout for fixed-width terminal glyph placement across printable ASCII (`0x21..0x7E`).
 *
 * Every glyph receives an explicit `(x, y)` coordinate computed directly from `colOffset * cellWidthPx`
 * so column drift never accumulates across wide grids or fractional cell scales.
 */
internal class TerminalGlyphLayout(
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    val ascentPx: Float,
    val descentPx: Float,
) {
    val baselineInCellPx: Float = (cellHeightPx - (descentPx - ascentPx)) * 0.5f - ascentPx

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
    }
}

/**
 * Reusable primitive-array buffer for batched `Canvas.drawGlyphs` calls.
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
