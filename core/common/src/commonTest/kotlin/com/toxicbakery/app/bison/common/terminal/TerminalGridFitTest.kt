package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.CursorState
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tests use a cell of 10 by 20 px and a font size of 14 sp. The minimum font size is 7 sp, so the smallest
 * scale is 0.5 and the smallest cell is 5 by 10 px.
 */
class TerminalGridFitTest {
    private fun fit(
        canvasWidthPx: Float = 1000f,
        canvasHeightPx: Float = 600f,
        cellWidthPx: Float = 10f,
        cellHeightPx: Float = 20f,
        fontSizeSp: Float = 14f,
        frameCols: Int,
        frameRows: Int,
        cursorCol: Int? = null,
        cursorRow: Int? = null,
    ): TerminalGridFit = fitTerminalGrid(
        canvasWidthPx = canvasWidthPx,
        canvasHeightPx = canvasHeightPx,
        cellWidthPx = cellWidthPx,
        cellHeightPx = cellHeightPx,
        fontSizeSp = fontSizeSp,
        frameCols = frameCols,
        frameRows = frameRows,
        cursorCol = cursorCol,
        cursorRow = cursorRow,
    )

    private fun assertNear(expected: Float, actual: Float) = assertEquals(expected, actual, TOLERANCE)

    private fun emptyFrame(cols: Int, rows: Int, cursor: CursorState? = null): PaneSurfaceFrame =
        PaneSurfaceFrame(
            frame = FrameData(
                width = cols.toUShort(),
                height = rows.toUShort(),
                cells = List(cols * rows) { CellData.EMPTY },
                cursor = cursor,
            ),
            panes = emptyList(),
        )

    private fun fitFrame(
        frame: PaneSurfaceFrame?,
        canvasWidthPx: Float = 1000f,
        canvasHeightPx: Float = 600f,
    ): TerminalGridFit = fitTerminalGrid(
        frame = frame?.frame,
        canvasWidthPx = canvasWidthPx,
        canvasHeightPx = canvasHeightPx,
        cellWidthPx = 10f,
        cellHeightPx = 20f,
        fontSizeSp = 14f,
    )

    @Test
    fun aGridThatFitsKeepsTheSelectedFontSize() {
        val result = fit(frameCols = 100, frameRows = 30)
        assertNear(1f, result.scale)
        assertNear(10f, result.cellWidthPx)
        assertNear(20f, result.cellHeightPx)
        assertNear(0f, result.originXPx)
        assertNear(0f, result.originYPx)
        assertEquals(0, result.firstVisibleCol)
        assertEquals(0, result.firstVisibleRow)
        assertEquals(100, result.visibleCols)
        assertEquals(30, result.visibleRows)
        assertFalse(result.isEmpty)
    }

    @Test
    fun aGridSmallerThanTheCanvasDoesNotGrowAndIsInTheCenter() {
        val result = fit(frameCols = 80, frameRows = 20)
        assertNear(1f, result.scale)
        assertNear(100f, result.originXPx)
        assertNear(100f, result.originYPx)
        assertEquals(80, result.visibleCols)
        assertEquals(20, result.visibleRows)
    }

    @Test
    fun aGridThatIsTooWideGetsOneSmallerScaleForTheWidthAndTheHeight() {
        val result = fit(frameCols = 125, frameRows = 30)
        assertNear(0.8f, result.scale)
        assertNear(8f, result.cellWidthPx)
        assertNear(16f, result.cellHeightPx)
        assertNear(10f / 20f, result.cellWidthPx / result.cellHeightPx)
        assertEquals(125, result.visibleCols)
        assertEquals(30, result.visibleRows)
        assertNear(0f, result.originXPx)
        assertNear(60f, result.originYPx)
    }

    @Test
    fun aGridThatIsTooHighGetsOneSmallerScaleForTheWidthAndTheHeight() {
        val result = fit(frameCols = 100, frameRows = 40)
        assertNear(0.75f, result.scale)
        assertNear(7.5f, result.cellWidthPx)
        assertNear(15f, result.cellHeightPx)
        assertEquals(100, result.visibleCols)
        assertEquals(40, result.visibleRows)
        assertNear(125f, result.originXPx)
        assertNear(0f, result.originYPx)
    }

    @Test
    fun aScaledGridThatFitsExactlyKeepsAllItsCells() {
        // The cell is 21 by 40 px at 13 sp. Each of these grids fits at a scale between 7 / 13 and 1.
        for (cols in 52..95) {
            val result = fit(
                canvasWidthPx = 1080f,
                canvasHeightPx = 2000f,
                cellWidthPx = 21f,
                cellHeightPx = 40f,
                fontSizeSp = 13f,
                frameCols = cols,
                frameRows = 50,
            )
            assertEquals(cols, result.visibleCols, "cols=$cols")
            assertEquals(50, result.visibleRows, "cols=$cols")
            assertTrue(result.scale < 1f, "cols=$cols")
            assertNear(21f / 40f, result.cellWidthPx / result.cellHeightPx)
        }
    }

    @Test
    fun theScaleStopsAtTheMinimumFontSize() {
        val result = fit(frameCols = 250, frameRows = 30)
        assertNear(0.5f, result.scale)
        assertNear(5f, result.cellWidthPx)
        assertNear(10f, result.cellHeightPx)
        assertEquals(200, result.visibleCols)
        assertEquals(30, result.visibleRows)
        assertEquals(0, result.firstVisibleCol)
        assertNear(0f, result.originXPx)
        assertNear(150f, result.originYPx)
    }

    @Test
    fun aCursorOnTheFirstRowKeepsTheFirstRowsInView() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 0)
        assertNear(0.5f, result.scale)
        assertEquals(10, result.visibleRows)
        assertEquals(0, result.firstVisibleRow)
        assertNear(0f, result.originYPx)
        assertCursorRowInView(result, cursorRow = 0, canvasHeightPx = 100f)
    }

    @Test
    fun aCursorOnAMiddleRowIsTheLastVisibleRow() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 12)
        assertEquals(10, result.visibleRows)
        assertEquals(3, result.firstVisibleRow)
        assertNear(-30f, result.originYPx)
        assertCursorRowInView(result, cursorRow = 12, canvasHeightPx = 100f)
    }

    @Test
    fun aCursorOnTheLastRowKeepsTheLastRowsInView() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 23)
        assertEquals(10, result.visibleRows)
        assertEquals(14, result.firstVisibleRow)
        assertNear(-140f, result.originYPx)
        assertCursorRowInView(result, cursorRow = 23, canvasHeightPx = 100f)
    }

    @Test
    fun eachCursorRowIsInView() {
        for (cursorRow in 0..23) {
            val result =
                fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = cursorRow)
            assertCursorRowInView(result, cursorRow = cursorRow, canvasHeightPx = 100f)
            // The last rows stay in view when they contain the cursor row.
            val expectedFirstRow = if (cursorRow >= 14) 14 else maxOf(0, cursorRow - 9)
            assertEquals(expectedFirstRow, result.firstVisibleRow, "cursorRow=$cursorRow")
        }
    }

    @Test
    fun aGridWithNoCursorShowsTheLastRows() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24)
        assertEquals(10, result.visibleRows)
        assertEquals(14, result.firstVisibleRow)
    }

    @Test
    fun aCursorRowAfterTheGridCountsAsTheLastRow() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 99)
        assertEquals(14, result.firstVisibleRow)
    }

    @Test
    fun theCursorColumnIsInViewWhenTheGridIsTooWide() {
        fun fitNarrow(cursorCol: Int?) =
            fit(canvasWidthPx = 300f, frameCols = 100, frameRows = 30, cursorCol = cursorCol, cursorRow = 0)

        val noCursor = fitNarrow(cursorCol = null)
        assertNear(0.5f, noCursor.scale)
        assertEquals(60, noCursor.visibleCols)
        assertEquals(0, noCursor.firstVisibleCol)

        assertEquals(0, fitNarrow(cursorCol = 10).firstVisibleCol)
        assertEquals(0, fitNarrow(cursorCol = 59).firstVisibleCol)
        assertEquals(1, fitNarrow(cursorCol = 60).firstVisibleCol)
        assertEquals(16, fitNarrow(cursorCol = 75).firstVisibleCol)
        assertEquals(40, fitNarrow(cursorCol = 99).firstVisibleCol)

        val atCol75 = fitNarrow(cursorCol = 75)
        assertTrue(atCol75.isVisible(75, 0))
        assertNear(-80f, atCol75.originXPx)
    }

    @Test
    fun aCanvasWithNoSizeShowsNoCell() {
        val cases = listOf(
            fit(canvasWidthPx = 0f, canvasHeightPx = 0f, frameCols = 100, frameRows = 30),
            fit(canvasWidthPx = 0f, frameCols = 100, frameRows = 30),
            fit(canvasHeightPx = 0f, frameCols = 100, frameRows = 30),
            fit(canvasWidthPx = -5f, frameCols = 100, frameRows = 30),
            fit(canvasHeightPx = Float.NaN, frameCols = 100, frameRows = 30),
            fit(canvasWidthPx = Float.POSITIVE_INFINITY, frameCols = 100, frameRows = 30),
        )
        for (result in cases) {
            assertTrue(result.isEmpty)
            assertEquals(TerminalGridFit.EMPTY, result)
            assertNull(result.cellAt(0f, 0f))
            assertNull(result.nearestCellAt(0f, 0f))
        }
    }

    @Test
    fun aCellOrAGridWithNoSizeShowsNoCell() {
        assertTrue(fit(cellWidthPx = 0f, frameCols = 100, frameRows = 30).isEmpty)
        assertTrue(fit(cellHeightPx = 0f, frameCols = 100, frameRows = 30).isEmpty)
        assertTrue(fit(cellHeightPx = Float.NaN, frameCols = 100, frameRows = 30).isEmpty)
        assertTrue(fit(frameCols = 0, frameRows = 30).isEmpty)
        assertTrue(fit(frameCols = 100, frameRows = 0).isEmpty)
        assertTrue(fit(frameCols = 0, frameRows = 0).isEmpty)
    }

    @Test
    fun aCanvasSmallerThanOneCellShowsNoCell() {
        // The smallest cell is 5 by 10 px.
        assertTrue(fit(canvasHeightPx = 9f, frameCols = 100, frameRows = 24, cursorRow = 23).isEmpty)
        assertTrue(fit(canvasWidthPx = 4f, frameCols = 100, frameRows = 24, cursorRow = 23).isEmpty)
        assertTrue(fit(canvasWidthPx = 4f, canvasHeightPx = 9f, frameCols = 100, frameRows = 24).isEmpty)
    }

    @Test
    fun aCanvasOfOneCellShowsTheCursorCell() {
        val result = fit(
            canvasWidthPx = 5f,
            canvasHeightPx = 10f,
            frameCols = 100,
            frameRows = 24,
            cursorCol = 42,
            cursorRow = 7,
        )
        assertEquals(1, result.visibleCols)
        assertEquals(1, result.visibleRows)
        assertEquals(42, result.firstVisibleCol)
        assertEquals(7, result.firstVisibleRow)
        assertEquals(TerminalGridCell(col = 42, row = 7), result.cellAt(2f, 5f))
    }

    @Test
    fun aFrameWithNoPaneAndNoCursorFits() {
        val result = fitFrame(emptyFrame(cols = 20, rows = 8))
        assertNear(1f, result.scale)
        assertEquals(20, result.visibleCols)
        assertEquals(8, result.visibleRows)
        assertNear(400f, result.originXPx)
        assertNear(220f, result.originYPx)
    }

    @Test
    fun aFrameWithNoPaneAndNoCursorShowsItsLastRowsInAShortCanvas() {
        val result = fitFrame(emptyFrame(cols = 20, rows = 8), canvasHeightPx = 50f)
        assertNear(0.5f, result.scale)
        assertEquals(5, result.visibleRows)
        assertEquals(3, result.firstVisibleRow)
    }

    @Test
    fun aFrameWithNoPaneInACanvasWithNoSizeShowsNoCell() {
        assertTrue(fitFrame(emptyFrame(cols = 20, rows = 8), canvasHeightPx = 0f).isEmpty)
        assertTrue(fitFrame(emptyFrame(cols = 20, rows = 8), canvasWidthPx = 0f).isEmpty)
    }

    @Test
    fun aNullFrameOrAFrameWithNoCellShowsNoCell() {
        assertTrue(fitFrame(null).isEmpty)
        assertTrue(fitFrame(emptyFrame(cols = 0, rows = 0)).isEmpty)
    }

    @Test
    fun onlyAVisibleCursorOfTheFrameMovesTheVisibleRows() {
        val visible = CursorState(x = 0u, y = 0u, visible = true)
        val hidden = CursorState(x = 0u, y = 0u, visible = false)
        val withVisibleCursor = fitFrame(emptyFrame(cols = 20, rows = 8, cursor = visible), canvasHeightPx = 50f)
        val withHiddenCursor = fitFrame(emptyFrame(cols = 20, rows = 8, cursor = hidden), canvasHeightPx = 50f)
        assertEquals(0, withVisibleCursor.firstVisibleRow)
        assertEquals(3, withHiddenCursor.firstVisibleRow)
    }

    @Test
    fun theFontSizeStaysInTheRangeThatTheUserCanSelect() {
        assertNear(7f, coerceTerminalFontSizeSp(3f))
        assertNear(13f, coerceTerminalFontSizeSp(13f))
        assertNear(28f, coerceTerminalFontSizeSp(40f))
    }

    @Test
    fun theSmallestScaleIsARatioOfTwoFontSizes() {
        assertNear(0.5f, minTerminalScale(14f))
        assertNear(0.25f, minTerminalScale(28f))
        assertNear(7f / 13f, minTerminalScale(13f))
        assertNear(1f, minTerminalScale(7f))
        assertNear(1f, minTerminalScale(5f))
        assertNear(1f, minTerminalScale(0f))
        assertNear(1f, minTerminalScale(Float.NaN))
    }

    @Test
    fun aLargerFontScaleOfTheSystemGivesLargerCellsAndTheSameSmallestScale() {
        // A font scale of 1.3 makes each cell 1.3 times larger in px. The font size in sp does not change.
        val normal = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorRow = 23)
        val large = fit(
            canvasHeightPx = 100f,
            cellWidthPx = 13f,
            cellHeightPx = 26f,
            frameCols = 100,
            frameRows = 24,
            cursorRow = 23,
        )
        assertNear(0.5f, normal.scale)
        assertNear(0.5f, large.scale)
        assertNear(6.5f, large.cellWidthPx)
        assertNear(13f, large.cellHeightPx)
        assertEquals(10, normal.visibleRows)
        assertEquals(7, large.visibleRows)
        assertEquals(17, large.firstVisibleRow)
        assertCursorRowInView(large, cursorRow = 23, canvasHeightPx = 100f)
    }

    @Test
    fun aCanvasPositionGivesTheCellBelowIt() {
        // The cell is 5 by 10 px. The visible part is the rows 3 to 12, and it starts at x = 250 and y = 0.
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 12)
        assertEquals(TerminalGridCell(col = 0, row = 3), result.cellAt(250f, 0f))
        assertEquals(TerminalGridCell(col = 0, row = 3), result.cellAt(254.9f, 9.9f))
        assertEquals(TerminalGridCell(col = 1, row = 4), result.cellAt(255f, 10f))
        assertEquals(TerminalGridCell(col = 99, row = 12), result.cellAt(749.9f, 99.9f))
    }

    @Test
    fun aCanvasPositionOutsideTheVisiblePartGivesNoCell() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 12)
        assertNull(result.cellAt(249.9f, 5f))
        assertNull(result.cellAt(750f, 5f))
        assertNull(result.cellAt(300f, -0.1f))
        assertNull(result.cellAt(300f, 100f))
        assertNull(result.cellAt(Float.NaN, 5f))
    }

    @Test
    fun theNearestCellOfAPositionOutsideTheVisiblePartIsOnTheEdge() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 12)
        assertEquals(TerminalGridCell(col = 0, row = 3), result.nearestCellAt(0f, -50f))
        assertEquals(TerminalGridCell(col = 99, row = 12), result.nearestCellAt(2000f, 2000f))
        assertEquals(TerminalGridCell(col = 0, row = 7), result.nearestCellAt(100f, 45f))
        assertEquals(TerminalGridCell(col = 10, row = 12), result.nearestCellAt(302f, 500f))
        assertEquals(result.cellAt(402f, 55f), result.nearestCellAt(402f, 55f))
    }

    @Test
    fun aCellGivesItsCanvasPosition() {
        val result = fit(canvasHeightPx = 100f, frameCols = 100, frameRows = 24, cursorCol = 0, cursorRow = 12)
        assertNear(250f, result.columnLeftPx(0))
        assertNear(255f, result.columnLeftPx(1))
        assertNear(-30f, result.rowTopPx(0))
        assertNear(0f, result.rowTopPx(3))
        assertNear(90f, result.rowTopPx(12))
        assertNear(250f, result.visibleLeftPx)
        assertNear(0f, result.visibleTopPx)
        assertNear(500f, result.visibleWidthPx)
        assertNear(100f, result.visibleHeightPx)
        assertTrue(result.isVisible(0, 3))
        assertTrue(result.isVisible(99, 12))
        assertFalse(result.isVisible(0, 2))
        assertFalse(result.isVisible(0, 13))
        assertFalse(result.isVisible(100, 5))
        assertFalse(result.isVisible(-1, 5))
    }

    @Test
    fun thePositionOfEachVisibleCellGivesTheSameCell() {
        // A 120 by 40 frame on a phone: the scale is 7 / 13, and the canvas shows 95 of the 120 columns.
        val result = fit(
            canvasWidthPx = 1080f,
            canvasHeightPx = 1500f,
            cellWidthPx = 21f,
            cellHeightPx = 40f,
            fontSizeSp = 13f,
            frameCols = 120,
            frameRows = 40,
            cursorCol = 110,
            cursorRow = 39,
        )
        assertNear(7f / 13f, result.scale)
        assertEquals(95, result.visibleCols)
        assertEquals(40, result.visibleRows)
        assertEquals(16, result.firstVisibleCol)
        for (row in result.firstVisibleRow until result.firstVisibleRow + result.visibleRows) {
            for (col in result.firstVisibleCol until result.firstVisibleCol + result.visibleCols) {
                val cell = TerminalGridCell(col, row)
                val centerX = result.columnLeftPx(col) + result.cellWidthPx / 2f
                val centerY = result.rowTopPx(row) + result.cellHeightPx / 2f
                assertEquals(cell, result.cellAt(centerX, centerY))
                assertEquals(cell, result.nearestCellAt(centerX, centerY))
                assertTrue(result.columnLeftPx(col) >= -TOLERANCE)
                assertTrue(result.columnLeftPx(col) + result.cellWidthPx <= 1080f + TOLERANCE)
                assertTrue(result.rowTopPx(row) >= -TOLERANCE)
                assertTrue(result.rowTopPx(row) + result.cellHeightPx <= 1500f + TOLERANCE)
            }
        }
    }

    private fun assertCursorRowInView(result: TerminalGridFit, cursorRow: Int, canvasHeightPx: Float) {
        assertTrue(result.isVisible(result.firstVisibleCol, cursorRow), "cursorRow=$cursorRow")
        assertTrue(result.rowTopPx(cursorRow) >= -TOLERANCE, "cursorRow=$cursorRow")
        val cursorRowBottomPx = result.rowTopPx(cursorRow) + result.cellHeightPx
        assertTrue(cursorRowBottomPx <= canvasHeightPx + TOLERANCE, "cursorRow=$cursorRow")
    }

    private companion object {
        const val TOLERANCE = 0.01f
    }
}
