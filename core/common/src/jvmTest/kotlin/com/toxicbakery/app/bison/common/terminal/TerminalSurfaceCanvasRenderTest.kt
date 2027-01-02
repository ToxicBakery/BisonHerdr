package com.toxicbakery.app.bison.common.terminal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.CursorShape
import com.toxicbakery.app.bison.protocol.CursorState
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.SurfaceRect
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class TerminalSurfaceCanvasRenderTest {

    @Test
    fun rendersDenseStyledBoxUnicodeFrameAndHandlesUpdatesWithoutError() = runComposeUiTest {
        val cols = 120
        val rows = 40
        var frame by mutableStateOf(styledFrame(cols, rows, revision = 1u))
        var palette by mutableStateOf(BisonThemes.GruvboxDark)
        var fontSizeSp by mutableFloatStateOf(12f)
        var echoUnderlines by mutableStateOf(true)

        setContent {
            BisonTheme(palette = palette) {
                Box(modifier = Modifier.size(960.dp, 640.dp)) {
                    TerminalSurfaceCanvas(
                        surfaceFrame = frame,
                        fontSizeSp = fontSizeSp,
                        predictiveEchoUnderlines = echoUnderlines,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("terminalSurfaceCanvas").assertIsDisplayed()

        // Incremental 2-row update
        frame = styledFrame(cols, rows, revision = 2u)
        waitForIdle()

        // Backspace line shrink and identical repeated divider rows
        frame = styledFrame(cols, rows, revision = 3u, promptText = "hello world")
        waitForIdle()
        frame = styledFrame(cols, rows, revision = 4u, promptText = "hello worl")
        waitForIdle()
        frame = styledFrame(cols, rows, revision = 5u, promptText = "hello wor")
        waitForIdle()

        // Theme switch + predictive echo toggle + zoom font size change
        palette = BisonThemes.TokyoNight
        echoUnderlines = false
        fontSizeSp = 15f
        waitForIdle()

        onNodeWithTag("terminalSurfaceCanvas").assertIsDisplayed()
    }

    private fun styledFrame(
        cols: Int,
        rows: Int,
        revision: ULong,
        promptText: String = "prompt> ",
    ): PaneSurfaceFrame {
        val cells = MutableList(cols * rows) { CellData.EMPTY }

        // Row 0 and row 4: identical box element dividers
        for (dividerRow in intArrayOf(0, 4)) {
            val base = dividerRow * cols
            cells[base] = CellData(symbol = "\u250C", fg = CellData.indexedColor(3))
            for (c in 1 until cols - 1) {
                cells[base + c] = CellData(symbol = "\u2500", fg = CellData.indexedColor(3))
            }
            cells[base + cols - 1] = CellData(symbol = "\u2510", fg = CellData.indexedColor(3))
        }

        // Row 3: prompt text that shrinks on backspace
        val row3 = 3 * cols
        for (c in promptText.indices) {
            if (c < cols) {
                cells[row3 + c] = CellData(symbol = promptText[c].toString())
            }
        }

        // Row 1: bold, italic, dim, reverse, underline, curly underline, strikethrough, echo
        val mods = listOf(
            CellData.MOD_BOLD,
            CellData.MOD_ITALIC,
            (CellData.MOD_BOLD.toInt() or CellData.MOD_ITALIC.toInt()).toUShort(),
            CellData.MOD_DIM,
            CellData.MOD_REVERSE,
            CellData.MOD_UNDERLINE,
            CellData.MOD_CURLY_UNDERLINE,
            CellData.MOD_STRIKETHROUGH,
            CellData.MOD_PREDICTED_ECHO,
        )
        for (c in 0 until cols) {
            val ch = ('!' + ((c + revision.toInt()) % 94)).toString()
            cells[cols + c] = CellData(
                symbol = ch,
                fg = CellData.rgbColor((c * 2) and 0xFF, 180, 240),
                bg = if (c % 8 == 0) CellData.indexedColor(235) else CellData.DEFAULT_COLOR,
                modifier = mods[c % mods.size],
            )
        }

        // Row 2: wide CJK characters with skip cells + emoji + block elements
        val row2 = 2 * cols
        cells[row2] = CellData(symbol = "\u4E2D", fg = CellData.indexedColor(2))
        cells[row2 + 1] = CellData(symbol = " ", skip = true)
        cells[row2 + 2] = CellData(symbol = "\uD83D\uDE80")
        cells[row2 + 3] = CellData(symbol = " ", skip = true)
        cells[row2 + 4] = CellData(symbol = "\u2588", fg = CellData.indexedColor(4))
        cells[row2 + 5] = CellData(symbol = "\u2591", fg = CellData.indexedColor(5))
        cells[row2 + 6] = CellData(symbol = "\u2592", fg = CellData.indexedColor(5))
        cells[row2 + 7] = CellData(symbol = "\u2593", fg = CellData.indexedColor(5))
        cells[row2 + 8] = CellData(symbol = "\u2598", fg = CellData.indexedColor(6))

        return PaneSurfaceFrame(
            revision = revision,
            frame = FrameData(
                width = cols.toUShort(),
                height = rows.toUShort(),
                cells = cells,
                cursor = CursorState(x = 5u, y = 1u, shape = CursorShape.Block, visible = true),
            ),
            panes = listOf(
                PaneSurfacePane(
                    paneId = "pane-main",
                    rect = SurfaceRect(0u, 0u, cols.toUShort(), rows.toUShort()),
                    focused = true,
                ),
            ),
        )
    }
}
