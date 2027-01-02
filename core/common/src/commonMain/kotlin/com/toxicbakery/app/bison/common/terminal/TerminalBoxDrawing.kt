package com.toxicbakery.app.bison.common.terminal

import kotlin.math.max
import kotlin.math.roundToInt

/** Returns true when [code] is a heavy Unicode box-element character. */
internal fun isHeavyBoxChar(code: Int): Boolean = when (code) {
    0x2501, 0x2503, 0x250F, 0x2513, 0x2517, 0x251B, 0x2523, 0x252B, 0x2533, 0x253B, 0x254B -> true
    else -> false
}

/** Replaces the alpha channel of [argb] with [alpha] in `0f..1f`. */
internal fun applyAlphaOverrideArgb(argb: Int, alpha: Float): Int {
    val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
    return (alphaByte shl 24) or (argb and 0x00FFFFFF)
}

/**
 * Emits geometric primitives for Unicode box and block elements in `U+2500..U+259F`.
 *
 * Returns true when this function handles [code], or false when the caller must render the glyph
 * through text fallback. A negative `alphaOverride` in [drawRect] indicates the base foreground
 * color with no alpha change.
 */
internal inline fun emitBoxOrBlockElement(
    code: Int,
    cellX: Float,
    cellY: Float,
    cellWidth: Float,
    cellHeight: Float,
    isBold: Boolean,
    drawHLine: (x1: Float, x2: Float, y: Float, stroke: Float) -> Unit,
    drawVLine: (x: Float, y1: Float, y2: Float, stroke: Float) -> Unit,
    drawRect: (left: Float, top: Float, width: Float, height: Float, alphaOverride: Float) -> Unit,
): Boolean {
    val midX = cellX + cellWidth * 0.5f
    val midY = cellY + cellHeight * 0.5f
    val rightX = cellX + cellWidth + 0.5f
    val bottomY = cellY + cellHeight + 0.5f
    val stroke = if (isBold || isHeavyBoxChar(code)) {
        max(1.8f, cellHeight * 0.12f)
    } else {
        max(1.1f, cellHeight * 0.07f)
    }

    return when (code) {
        // Horizontal lines
        0x2500, 0x2501, in 0x2504..0x2509, 0x254C, 0x254D, 0x2550, 0x2574, 0x2576, 0x2578, 0x257A, 0x257C, 0x257E -> {
            drawHLine(cellX, rightX, midY, stroke)
            true
        }
        // Vertical lines
        0x2502, 0x2503, 0x2506, 0x2507, 0x250A, 0x250B, 0x254E, 0x254F, 0x2551, 0x2575, 0x2577, 0x2579, 0x257B, 0x257D, 0x257F -> {
            drawVLine(midX, cellY, bottomY, stroke)
            true
        }
        // Top-left corners
        in 0x250C..0x250F, in 0x2552..0x2554, 0x256D -> {
            drawHLine(midX, rightX, midY, stroke)
            drawVLine(midX, midY, bottomY, stroke)
            true
        }
        // Top-right corners
        in 0x2510..0x2513, in 0x2555..0x2557, 0x256E -> {
            drawHLine(cellX, midX, midY, stroke)
            drawVLine(midX, midY, bottomY, stroke)
            true
        }
        // Bottom-left corners
        in 0x2514..0x2517, in 0x2558..0x255A, 0x2570 -> {
            drawVLine(midX, cellY, midY, stroke)
            drawHLine(midX, rightX, midY, stroke)
            true
        }
        // Bottom-right corners
        in 0x2518..0x251B, in 0x255B..0x255D, 0x256F -> {
            drawVLine(midX, cellY, midY, stroke)
            drawHLine(cellX, midX, midY, stroke)
            true
        }
        // Left tees
        in 0x251C..0x2523, in 0x255E..0x2560 -> {
            drawVLine(midX, cellY, bottomY, stroke)
            drawHLine(midX, rightX, midY, stroke)
            true
        }
        // Right tees
        in 0x2524..0x252B, in 0x2561..0x2563 -> {
            drawVLine(midX, cellY, bottomY, stroke)
            drawHLine(cellX, midX, midY, stroke)
            true
        }
        // Top tees
        in 0x252C..0x2533, in 0x2564..0x2566 -> {
            drawHLine(cellX, rightX, midY, stroke)
            drawVLine(midX, midY, bottomY, stroke)
            true
        }
        // Bottom tees
        in 0x2534..0x253B, in 0x2567..0x2569 -> {
            drawHLine(cellX, rightX, midY, stroke)
            drawVLine(midX, cellY, midY, stroke)
            true
        }
        // Crosses
        in 0x253C..0x254B, in 0x256A..0x256C -> {
            drawHLine(cellX, rightX, midY, stroke)
            drawVLine(midX, cellY, bottomY, stroke)
            true
        }
        // Block elements
        0x2580 -> {
            drawRect(cellX, cellY, cellWidth + 0.5f, cellHeight * 0.5f, -1f)
            true
        }
        in 0x2581..0x2588 -> {
            val frac = (code - 0x2580).toFloat() / 8f
            val h = cellHeight * frac
            drawRect(cellX, cellY + cellHeight - h, cellWidth + 0.5f, h + 0.5f, -1f)
            true
        }
        in 0x2589..0x258F -> {
            val frac = (0x2590 - code).toFloat() / 8f
            drawRect(cellX, cellY, cellWidth * frac + 0.5f, cellHeight + 0.5f, -1f)
            true
        }
        0x2590 -> {
            drawRect(midX, cellY, cellWidth * 0.5f + 0.5f, cellHeight + 0.5f, -1f)
            true
        }
        0x2591 -> {
            drawRect(cellX, cellY, cellWidth + 0.5f, cellHeight + 0.5f, 0.25f)
            true
        }
        0x2592 -> {
            drawRect(cellX, cellY, cellWidth + 0.5f, cellHeight + 0.5f, 0.50f)
            true
        }
        0x2593 -> {
            drawRect(cellX, cellY, cellWidth + 0.5f, cellHeight + 0.5f, 0.75f)
            true
        }
        else -> false
    }
}
