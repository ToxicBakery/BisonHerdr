package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import kotlin.math.abs

/**
 * Resolves Herdr wire cell colors (`0x00_00_00_00` default, `0x01_00_00_XX` 256-color palette,
 * `0x02_RR_GG_BB` 24-bit TrueColor) against the active [BisonThemePalette].
 */
object TerminalColorResolver {

    internal const val TAG_MASK: UInt = 0xFF000000u
    internal const val TAG_DEFAULT: UInt = 0x00000000u
    internal const val TAG_INDEXED: UInt = 0x01000000u
    internal const val TAG_RGB: UInt = 0x02000000u
    internal const val DIM_ALPHA: Float = 0.62f

    // Exact alpha byte of Color.copy(alpha = 0.62f) in sRGB: round(0.62f * 255f) = 158 = 0x9E.
    internal const val OPAQUE_ALPHA_BITS: Int = -0x1000000 // 0xFF000000
    internal const val DIM_ALPHA_BITS: Int = -0x62000000 // 0x9E000000

    private val cubeSteps = intArrayOf(0, 95, 135, 175, 215, 255)

    // Fixed entries for 256-color indices 16..255 do not depend on the theme palette.
    private val fixedIndexedColors: LongArray = LongArray(256)
    private val fixedIndexedDimColors: LongArray = LongArray(256)
    private val fixedIndexedArgb: IntArray = IntArray(256)
    private val fixedIndexedDimArgb: IntArray = IntArray(256)

    init {
        for (index in 16 until 256) {
            val color = if (index < 232) {
                val cubeIndex = index - 16
                val r = cubeSteps[(cubeIndex / 36) % 6]
                val g = cubeSteps[(cubeIndex / 6) % 6]
                val b = cubeSteps[cubeIndex % 6]
                Color(r, g, b)
            } else {
                val gray = (8 + (index - 232) * 10).coerceIn(0, 255)
                Color(gray, gray, gray)
            }
            val dimColor = color.copy(alpha = DIM_ALPHA)
            fixedIndexedColors[index] = color.value.toLong()
            fixedIndexedDimColors[index] = dimColor.value.toLong()
            fixedIndexedArgb[index] = color.toArgb()
            fixedIndexedDimArgb[index] = dimColor.toArgb()
        }
    }

    fun resolveForeground(
        encodedColor: UInt,
        palette: BisonThemePalette,
        isDim: Boolean = false,
    ): Color {
        val tag = encodedColor and TAG_MASK
        return when (tag) {
            TAG_DEFAULT -> if (isDim) palette.text.copy(alpha = DIM_ALPHA) else palette.text
            TAG_RGB -> decodeTrueColor(encodedColor, isDim)
            TAG_INDEXED -> {
                val index = (encodedColor and 0xFFu).toInt()
                if (index >= 16) {
                    val packed = if (isDim) fixedIndexedDimColors[index] else fixedIndexedColors[index]
                    Color(packed.toULong())
                } else {
                    val base = decodeAnsi16(index, palette)
                    if (isDim) base.copy(alpha = DIM_ALPHA) else base
                }
            }
            else -> if (isDim) palette.text.copy(alpha = DIM_ALPHA) else palette.text
        }
    }

    fun resolveBackground(
        encodedColor: UInt,
        palette: BisonThemePalette,
    ): Color = when (encodedColor and TAG_MASK) {
        TAG_DEFAULT -> palette.terminalBg
        TAG_RGB -> decodeTrueColor(encodedColor, isDim = false)
        TAG_INDEXED -> {
            val index = (encodedColor and 0xFFu).toInt()
            if (index >= 16) Color(fixedIndexedColors[index].toULong()) else decodeAnsi16(index, palette)
        }
        else -> palette.terminalBg
    }

    internal fun decodeTrueColor(encoded: UInt, isDim: Boolean): Color {
        val alphaBits = if (isDim) DIM_ALPHA_BITS else OPAQUE_ALPHA_BITS
        return Color(alphaBits or (encoded.toInt() and 0x00FFFFFF))
    }

    internal fun decodeTrueColorArgb(encoded: UInt, isDim: Boolean): Int {
        val alphaBits = if (isDim) DIM_ALPHA_BITS else OPAQUE_ALPHA_BITS
        return alphaBits or (encoded.toInt() and 0x00FFFFFF)
    }

    fun decodeIndexed256(index: Int, palette: BisonThemePalette): Color {
        val clamped = index.coerceIn(0, 255)
        return if (clamped < 16) {
            decodeAnsi16(clamped, palette)
        } else {
            Color(fixedIndexedColors[clamped].toULong())
        }
    }

    internal fun populatePaletteTables(
        palette: BisonThemePalette,
        colorsOut: LongArray,
        dimColorsOut: LongArray,
        argbOut: IntArray,
        dimArgbOut: IntArray,
    ) {
        for (index in 0 until 16) {
            val base = decodeAnsi16(index, palette)
            val dim = base.copy(alpha = DIM_ALPHA)
            colorsOut[index] = base.value.toLong()
            dimColorsOut[index] = dim.value.toLong()
            argbOut[index] = base.toArgb()
            dimArgbOut[index] = dim.toArgb()
        }
        fixedIndexedColors.copyInto(colorsOut, destinationOffset = 16, startIndex = 16, endIndex = 256)
        fixedIndexedDimColors.copyInto(dimColorsOut, destinationOffset = 16, startIndex = 16, endIndex = 256)
        fixedIndexedArgb.copyInto(argbOut, destinationOffset = 16, startIndex = 16, endIndex = 256)
        fixedIndexedDimArgb.copyInto(dimArgbOut, destinationOffset = 16, startIndex = 16, endIndex = 256)
    }

    private fun decodeAnsi16(index: Int, palette: BisonThemePalette): Color = when (index) {
        0 -> palette.terminalBg
        1 -> palette.red
        2 -> palette.green
        3 -> palette.accent
        4 -> Color(0xFF61AFEF)
        5 -> palette.mauve
        6 -> Color(0xFF56B6C2)
        7 -> palette.text
        8 -> palette.text.copy(alpha = 0.48f)
        9 -> palette.red
        10 -> palette.green
        11 -> palette.accent
        12 -> Color(0xFF89B4FA)
        13 -> palette.mauve
        14 -> Color(0xFF88C0D0)
        else -> Color.White
    }
}

/**
 * Per-palette lookup table for terminal cell color resolution.
 *
 * The table precomputes all 256 indexed colors and their dim variants in Compose [Color] and
 * packed ARGB formats so the cell draw loop performs zero divisions and zero allocations.
 */
internal class TerminalColorLut(
    val palette: BisonThemePalette,
) {
    val defaultFg: Color = palette.text
    val defaultFgDim: Color = palette.text.copy(alpha = TerminalColorResolver.DIM_ALPHA)
    val defaultBg: Color = palette.terminalBg

    val defaultFgArgb: Int = defaultFg.toArgb()
    val defaultFgDimArgb: Int = defaultFgDim.toArgb()
    val defaultBgArgb: Int = defaultBg.toArgb()
    val redArgb: Int = palette.red.toArgb()

    private val indexedColors = LongArray(256)
    private val indexedDimColors = LongArray(256)
    private val indexedArgb = IntArray(256)
    private val indexedDimArgb = IntArray(256)

    init {
        TerminalColorResolver.populatePaletteTables(
            palette = palette,
            colorsOut = indexedColors,
            dimColorsOut = indexedDimColors,
            argbOut = indexedArgb,
            dimArgbOut = indexedDimArgb,
        )
    }

    fun resolveForeground(encodedColor: UInt, isDim: Boolean): Color = when (encodedColor and TerminalColorResolver.TAG_MASK) {
        TerminalColorResolver.TAG_DEFAULT -> if (isDim) defaultFgDim else defaultFg
        TerminalColorResolver.TAG_INDEXED -> {
            val idx = (encodedColor and 0xFFu).toInt()
            val packed = if (isDim) indexedDimColors[idx] else indexedColors[idx]
            Color(packed.toULong())
        }
        TerminalColorResolver.TAG_RGB -> TerminalColorResolver.decodeTrueColor(encodedColor, isDim)
        else -> if (isDim) defaultFgDim else defaultFg
    }

    fun resolveBackground(encodedColor: UInt): Color = when (encodedColor and TerminalColorResolver.TAG_MASK) {
        TerminalColorResolver.TAG_DEFAULT -> defaultBg
        TerminalColorResolver.TAG_INDEXED -> Color(indexedColors[(encodedColor and 0xFFu).toInt()].toULong())
        TerminalColorResolver.TAG_RGB -> TerminalColorResolver.decodeTrueColor(encodedColor, isDim = false)
        else -> defaultBg
    }

    fun resolveForegroundArgb(encodedColor: UInt, isDim: Boolean): Int = when (encodedColor and TerminalColorResolver.TAG_MASK) {
        TerminalColorResolver.TAG_DEFAULT -> if (isDim) defaultFgDimArgb else defaultFgArgb
        TerminalColorResolver.TAG_INDEXED -> {
            val idx = (encodedColor and 0xFFu).toInt()
            if (isDim) indexedDimArgb[idx] else indexedArgb[idx]
        }
        TerminalColorResolver.TAG_RGB -> TerminalColorResolver.decodeTrueColorArgb(encodedColor, isDim)
        else -> if (isDim) defaultFgDimArgb else defaultFgArgb
    }

    fun resolveBackgroundArgb(encodedColor: UInt): Int = when (encodedColor and TerminalColorResolver.TAG_MASK) {
        TerminalColorResolver.TAG_DEFAULT -> defaultBgArgb
        TerminalColorResolver.TAG_INDEXED -> indexedArgb[(encodedColor and 0xFFu).toInt()]
        TerminalColorResolver.TAG_RGB -> TerminalColorResolver.decodeTrueColorArgb(encodedColor, isDim = false)
        else -> defaultBgArgb
    }
}

/**
 * Canonical magnetic snap stops for BSP split dividers (25%, 33%, 50%, 67%, 75%).
 */
val SPLIT_SNAP_STOPS: FloatArray = floatArrayOf(0.25f, 0.3333f, 0.50f, 0.6667f, 0.75f)

/**
 * Clamps [rawRatio] to `[0.10f, 0.90f]` and snaps to the nearest canonical BSP stop when within
 * [snapTolerance].
 */
fun snapSplitRatio(
    rawRatio: Float,
    snapTolerance: Float = 0.03f,
): Float {
    val clamped = rawRatio.coerceIn(0.10f, 0.90f)
    for (stop in SPLIT_SNAP_STOPS) {
        if (abs(clamped - stop) <= snapTolerance) {
            return stop
        }
    }
    return clamped
}
