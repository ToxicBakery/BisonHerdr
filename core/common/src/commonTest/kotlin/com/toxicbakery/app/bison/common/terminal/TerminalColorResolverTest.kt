package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.protocol.CellData
import kotlin.test.Test
import kotlin.test.assertEquals

class TerminalColorResolverTest {

    private val referenceCubeSteps = intArrayOf(0, 95, 135, 175, 215, 255)

    private fun referenceDecodeAnsi16(index: Int, palette: BisonThemePalette): Color = when (index) {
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

    private fun referenceDecodeIndexed256(index: Int, palette: BisonThemePalette): Color {
        val clamped = index.coerceIn(0, 255)
        return when {
            clamped < 16 -> referenceDecodeAnsi16(clamped, palette)
            clamped < 232 -> {
                val cubeIndex = clamped - 16
                val r = referenceCubeSteps[(cubeIndex / 36) % 6]
                val g = referenceCubeSteps[(cubeIndex / 6) % 6]
                val b = referenceCubeSteps[cubeIndex % 6]
                Color(r, g, b)
            }
            else -> {
                val gray = (8 + (clamped - 232) * 10).coerceIn(0, 255)
                Color(gray, gray, gray)
            }
        }
    }

    private fun referenceResolveForeground(
        encodedColor: UInt,
        palette: BisonThemePalette,
        isDim: Boolean,
    ): Color {
        val base = when (encodedColor and 0xFF000000u) {
            0x00000000u -> palette.text
            0x02000000u -> {
                val r = ((encodedColor shr 16) and 0xFFu).toInt()
                val g = ((encodedColor shr 8) and 0xFFu).toInt()
                val b = (encodedColor and 0xFFu).toInt()
                Color(r, g, b)
            }
            0x01000000u -> referenceDecodeIndexed256((encodedColor and 0xFFu).toInt(), palette)
            else -> palette.text
        }
        return if (isDim) base.copy(alpha = 0.62f) else base
    }

    private fun referenceResolveBackground(
        encodedColor: UInt,
        palette: BisonThemePalette,
    ): Color = when (encodedColor and 0xFF000000u) {
        0x00000000u -> palette.terminalBg
        0x02000000u -> {
            val r = ((encodedColor shr 16) and 0xFFu).toInt()
            val g = ((encodedColor shr 8) and 0xFFu).toInt()
            val b = (encodedColor and 0xFFu).toInt()
            Color(r, g, b)
        }
        0x01000000u -> referenceDecodeIndexed256((encodedColor and 0xFFu).toInt(), palette)
        else -> palette.terminalBg
    }

    @Test
    fun allIndexed256ColorsMatchReferenceBitForBitAcrossAllThemes() {
        for (palette in BisonThemes.all) {
            val lut = TerminalColorLut(palette)
            for (index in 0..255) {
                val encoded = CellData.indexedColor(index)
                val expectedBase = referenceDecodeIndexed256(index, palette)
                val expectedDim = expectedBase.copy(alpha = 0.62f)

                assertEquals(
                    expectedBase.value,
                    TerminalColorResolver.decodeIndexed256(index, palette).value,
                    "decodeIndexed256 mismatch palette=${palette.id} index=$index",
                )
                assertEquals(
                    expectedBase.value,
                    TerminalColorResolver.resolveForeground(encoded, palette, isDim = false).value,
                    "resolveForeground mismatch palette=${palette.id} index=$index",
                )
                assertEquals(
                    expectedDim.value,
                    TerminalColorResolver.resolveForeground(encoded, palette, isDim = true).value,
                    "resolveForeground(dim) mismatch palette=${palette.id} index=$index",
                )
                assertEquals(
                    expectedBase.value,
                    TerminalColorResolver.resolveBackground(encoded, palette).value,
                    "resolveBackground mismatch palette=${palette.id} index=$index",
                )

                assertEquals(expectedBase.value, lut.resolveForeground(encoded, isDim = false).value)
                assertEquals(expectedDim.value, lut.resolveForeground(encoded, isDim = true).value)
                assertEquals(expectedBase.value, lut.resolveBackground(encoded).value)

                assertEquals(expectedBase.toArgb(), lut.resolveForegroundArgb(encoded, isDim = false))
                assertEquals(expectedDim.toArgb(), lut.resolveForegroundArgb(encoded, isDim = true))
                assertEquals(expectedBase.toArgb(), lut.resolveBackgroundArgb(encoded))
            }
        }
    }

    @Test
    fun defaultUnknownTagAndTrueColorMatchReferenceBitForBit() {
        val samples = listOf(
            0x00000000u,
            0xFF123456u, // unknown tag falls back to default
            CellData.rgbColor(0, 0, 0),
            CellData.rgbColor(255, 255, 255),
            CellData.rgbColor(17, 34, 51),
            CellData.rgbColor(127, 128, 129),
            CellData.rgbColor(250, 12, 199),
            CellData.rgbColor(1, 2, 3),
        )

        for (palette in BisonThemes.all) {
            val lut = TerminalColorLut(palette)
            for (encoded in samples) {
                val expectedFg = referenceResolveForeground(encoded, palette, isDim = false)
                val expectedFgDim = referenceResolveForeground(encoded, palette, isDim = true)
                val expectedBg = referenceResolveBackground(encoded, palette)

                assertEquals(expectedFg.value, TerminalColorResolver.resolveForeground(encoded, palette, isDim = false).value)
                assertEquals(expectedFgDim.value, TerminalColorResolver.resolveForeground(encoded, palette, isDim = true).value)
                assertEquals(expectedBg.value, TerminalColorResolver.resolveBackground(encoded, palette).value)

                assertEquals(expectedFg.value, lut.resolveForeground(encoded, isDim = false).value)
                assertEquals(expectedFgDim.value, lut.resolveForeground(encoded, isDim = true).value)
                assertEquals(expectedBg.value, lut.resolveBackground(encoded).value)

                assertEquals(expectedFg.toArgb(), lut.resolveForegroundArgb(encoded, isDim = false))
                assertEquals(expectedFgDim.toArgb(), lut.resolveForegroundArgb(encoded, isDim = true))
                assertEquals(expectedBg.toArgb(), lut.resolveBackgroundArgb(encoded))
            }
        }
    }

    @Test
    fun reverseAndDimColorSwapMatchesReferenceSemantics() {
        val palette = BisonThemes.CatppuccinMocha
        val lut = TerminalColorLut(palette)
        val fgEnc = CellData.indexedColor(3)
        val bgEnc = CellData.rgbColor(32, 64, 96)

        val expectedRawFg = referenceResolveForeground(fgEnc, palette, isDim = true)
        val expectedRawBg = referenceResolveBackground(bgEnc, palette)
        // Reverse swaps fg and bg after dim applies to rawFg.
        val expectedEffectiveFg = expectedRawBg
        val expectedEffectiveBg = expectedRawFg

        val actualEffectiveFg = lut.resolveBackground(bgEnc)
        val actualEffectiveBg = lut.resolveForeground(fgEnc, isDim = true)

        assertEquals(expectedEffectiveFg.value, actualEffectiveFg.value)
        assertEquals(expectedEffectiveBg.value, actualEffectiveBg.value)
        assertEquals(expectedEffectiveFg.toArgb(), lut.resolveBackgroundArgb(bgEnc))
        assertEquals(expectedEffectiveBg.toArgb(), lut.resolveForegroundArgb(fgEnc, isDim = true))
    }

    @Test
    fun decodeIndexed256ClampsOutOfRangeIndices() {
        val palette = BisonThemes.GruvboxDark
        assertEquals(
            TerminalColorResolver.decodeIndexed256(0, palette).value,
            TerminalColorResolver.decodeIndexed256(-5, palette).value,
        )
        assertEquals(
            TerminalColorResolver.decodeIndexed256(255, palette).value,
            TerminalColorResolver.decodeIndexed256(999, palette).value,
        )
    }

    @Test
    fun alphaOverrideArgbMatchesComposeColorCopy() {
        val base = Color(0xFFAB34CD)
        val alphas = floatArrayOf(0.25f, 0.50f, 0.75f)
        for (alpha in alphas) {
            assertEquals(
                base.copy(alpha = alpha).toArgb(),
                applyAlphaOverrideArgb(base.toArgb(), alpha),
                "alpha=$alpha",
            )
        }
    }
}
