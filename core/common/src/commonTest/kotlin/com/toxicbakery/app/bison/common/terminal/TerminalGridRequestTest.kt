package com.toxicbakery.app.bison.common.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tests use a cell of 10 by 20 px and a font size of 14 sp. The minimum font size is 7 sp, so the smallest
 * scale is 0.5 and the smallest cell is 5 by 10 px.
 */
class TerminalGridRequestTest {
    private fun request(
        canvasWidthPx: Int,
        canvasHeightPx: Int,
        cellWidthPx: Int = 10,
        cellHeightPx: Int = 20,
        fontSizeSp: Float = 14f,
    ): TerminalGridRequest? = terminalGridRequest(
        canvasWidthPx = canvasWidthPx,
        canvasHeightPx = canvasHeightPx,
        cellWidthPx = cellWidthPx,
        cellHeightPx = cellHeightPx,
        fontSizeSp = fontSizeSp,
    )

    private fun fitOf(
        request: TerminalGridRequest,
        canvasWidthPx: Int,
        canvasHeightPx: Int,
        cellWidthPx: Int = 10,
        cellHeightPx: Int = 20,
        fontSizeSp: Float = 14f,
    ): TerminalGridFit = fitTerminalGrid(
        canvasWidthPx = canvasWidthPx.toFloat(),
        canvasHeightPx = canvasHeightPx.toFloat(),
        cellWidthPx = cellWidthPx.toFloat(),
        cellHeightPx = cellHeightPx.toFloat(),
        fontSizeSp = fontSizeSp,
        frameCols = request.cols,
        frameRows = request.rows,
    )

    @Test
    fun aLargeCanvasRequestsTheCellsThatFitAtTheSelectedFontSize() {
        assertEquals(
            TerminalGridRequest(cols = 100, rows = 30, cellWidthPx = 10, cellHeightPx = 20),
            request(canvasWidthPx = 1000, canvasHeightPx = 600),
        )
    }

    @Test
    fun aPartOfACellDoesNotCount() {
        assertEquals(
            TerminalGridRequest(cols = 100, rows = 30, cellWidthPx = 10, cellHeightPx = 20),
            request(canvasWidthPx = 1009, canvasHeightPx = 619),
        )
    }

    @Test
    fun aCanvasWithNoSizeSendsNoRequest() {
        assertNull(request(canvasWidthPx = 0, canvasHeightPx = 0))
        assertNull(request(canvasWidthPx = 0, canvasHeightPx = 600))
        assertNull(request(canvasWidthPx = 1000, canvasHeightPx = 0))
        assertNull(request(canvasWidthPx = -1, canvasHeightPx = 600))
        assertNull(request(canvasWidthPx = 1000, canvasHeightPx = 600, cellWidthPx = 0))
        assertNull(request(canvasWidthPx = 1000, canvasHeightPx = 600, cellHeightPx = 0))
    }

    @Test
    fun aCanvasSmallerThanOneCellSendsNoRequest() {
        assertNull(request(canvasWidthPx = 1000, canvasHeightPx = 9))
        assertNull(request(canvasWidthPx = 4, canvasHeightPx = 600))
    }

    @Test
    fun aShortCanvasRequestsTheMinimumRowsAtASmallerScale() {
        // Five rows fit at the selected font size. Eight rows fit at the scale 0.625.
        val result = request(canvasWidthPx = 1000, canvasHeightPx = 100)
        assertEquals(TerminalGridRequest(cols = 160, rows = 8, cellWidthPx = 6, cellHeightPx = 13), result)

        val fit = fitOf(assertNotNull(result), canvasWidthPx = 1000, canvasHeightPx = 100)
        assertEquals(0.625f, fit.scale, 0.001f)
        assertEquals(160, fit.visibleCols)
        assertEquals(8, fit.visibleRows)
    }

    @Test
    fun aNarrowCanvasRequestsTheMinimumColumnsAtASmallerScale() {
        // Fifteen columns fit at the selected font size. Twenty columns fit at the scale 0.75.
        val result = request(canvasWidthPx = 150, canvasHeightPx = 600)
        assertEquals(TerminalGridRequest(cols = 20, rows = 40, cellWidthPx = 8, cellHeightPx = 15), result)

        val fit = fitOf(assertNotNull(result), canvasWidthPx = 150, canvasHeightPx = 600)
        assertEquals(0.75f, fit.scale, 0.001f)
        assertEquals(20, fit.visibleCols)
        assertEquals(40, fit.visibleRows)
    }

    @Test
    fun aCanvasBelowTheMinimumGridUsesTheSmallestScale() {
        // Five rows fit at the smallest scale. The Herdr client makes eight rows, and the canvas shows five of them.
        val result = request(canvasWidthPx = 1000, canvasHeightPx = 50)
        assertEquals(TerminalGridRequest(cols = 200, rows = 8, cellWidthPx = 5, cellHeightPx = 10), result)

        val fit = fitOf(assertNotNull(result), canvasWidthPx = 1000, canvasHeightPx = 50)
        assertEquals(0.5f, fit.scale, 0.001f)
        assertEquals(200, fit.visibleCols)
        assertEquals(5, fit.visibleRows)
        assertEquals(3, fit.firstVisibleRow)
    }

    @Test
    fun theSelectedFontSizeAtTheMinimumDoesNotScale() {
        // At 7 sp the smallest scale is 1, so the request keeps the cell size.
        assertEquals(
            TerminalGridRequest(cols = 100, rows = 8, cellWidthPx = 10, cellHeightPx = 20),
            request(canvasWidthPx = 1000, canvasHeightPx = 100, fontSizeSp = 7f),
        )
    }

    @Test
    fun theRequestStaysInTheLimitsOfTheHerdrClients() {
        val result = assertNotNull(request(canvasWidthPx = 10_000, canvasHeightPx = 10_000))
        assertEquals(MAX_TERMINAL_GRID_COLS, result.cols)
        assertEquals(MAX_TERMINAL_GRID_ROWS, result.rows)
    }

    @Test
    fun theFrameOfTheRequestFitsInTheCanvas() {
        // The cell is 21 by 40 px at 13 sp. The minimum grid at the smallest scale is 227 by 173 px.
        val cellWidthPx = 21
        val cellHeightPx = 40
        val fontSizeSp = 13f
        val minScale = minTerminalScale(fontSizeSp)
        for (width in 1..1200 step 37) {
            for (height in 1..900 step 23) {
                val result = request(width, height, cellWidthPx, cellHeightPx, fontSizeSp) ?: continue
                val fit = fitOf(result, width, height, cellWidthPx, cellHeightPx, fontSizeSp)
                val case = "canvas=${width}x$height request=$result"
                assertFalse(fit.isEmpty, case)
                assertTrue(fit.scale >= minScale - 0.0001f, case)
                assertTrue(fit.scale <= 1f, case)
                if (width >= 228 && height >= 174) {
                    assertEquals(result.cols, fit.visibleCols, case)
                    assertEquals(result.rows, fit.visibleRows, case)
                }
            }
        }
    }
}
