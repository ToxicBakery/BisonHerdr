package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TerminalSelectionHandlesTest {

    /** A grid of 20 by 10 cells. Each cell is 10 by 20 px, and the canvas is 200 by 200 px. */
    private val fit = fitTerminalGrid(
        canvasWidthPx = 200f,
        canvasHeightPx = 200f,
        cellWidthPx = 10f,
        cellHeightPx = 20f,
        fontSizeSp = 13f,
        frameCols = 20,
        frameRows = 10,
    )

    private fun handles(startCol: Int, startRow: Int, endCol: Int, endRow: Int, fit: TerminalGridFit = this.fit) =
        terminalSelectionHandles(
            range = TerminalSelectionRange("p1", startCol, startRow, endCol, endRow),
            fit = fit,
            canvasWidthPx = 200f,
            canvasHeightPx = 200f,
            radiusPx = 10f,
        )

    @Test
    fun theHandlesAreBelowTheTwoEndsAndOutsideTheText() {
        val handles = assertNotNull(handles(5, 2, 9, 3))

        assertEquals(Offset(40f, 70f), handles.start)
        assertEquals(Offset(110f, 90f), handles.end)
    }

    @Test
    fun aHandleOfTheLastRowGoesAboveTheRowAndStaysInTheCanvas() {
        val handles = assertNotNull(handles(0, 9, 19, 9))

        assertEquals(Offset(10f, 170f), handles.start)
        assertEquals(Offset(190f, 170f), handles.end)
    }

    @Test
    fun aPressTakesTheNearestHandleInReach() {
        val handles = assertNotNull(handles(5, 2, 5, 2))

        assertEquals(TerminalSelectionEnd.Start, handles.nearest(Offset(35f, 75f), reachPx = 24f))
        assertEquals(TerminalSelectionEnd.End, handles.nearest(Offset(75f, 75f), reachPx = 24f))
        assertNull(handles.nearest(Offset(150f, 150f), reachPx = 24f))
    }

    @Test
    fun aCanvasThatShowsNoCellHasNoHandle() {
        assertNull(handles(0, 0, 1, 0, fit = TerminalGridFit.EMPTY))
    }

    /** The drag of the start handle at x = 40, y = 70, which moves the cell with the center at x = 55, y = 50. */
    private val startDrag = TerminalHandleDrag(
        down = Offset(40f, 70f),
        text = Offset(55f, 50f),
        canvasWidthPx = 200f,
        canvasHeightPx = 200f,
        edgePx = 30f,
    )

    @Test
    fun theTextFollowsTheFingerAtTheDistanceOfTheHandle() {
        assertEquals(Offset(55f, 50f), startDrag.textAt(Offset(40f, 70f)))
        assertEquals(Offset(115f, 130f), startDrag.textAt(Offset(100f, 150f)))
    }

    @Test
    fun aFingerAtTheEdgeOfTheCanvasGetsToTheFirstColumnAndTheLastRow() {
        assertEquals(Offset(0f, 200f), startDrag.textAt(Offset(0f, 200f)))
        assertEquals(0f, startDrag.textAt(Offset(-20f, 100f)).x.coerceAtLeast(0f))
    }

    @Test
    fun theTextMovesInTheDirectionOfTheFingerInTheEdgeZone() {
        val columns = (40 downTo 0).map { startDrag.textAt(Offset(it.toFloat(), 70f)).x }

        assertEquals(columns.sortedDescending(), columns)
    }

    @Test
    fun aDragThatStartsInTheEdgeZoneStartsAtItsCell() {
        val drag = TerminalHandleDrag(
            down = Offset(10f, 70f),
            text = Offset(25f, 50f),
            canvasWidthPx = 200f,
            canvasHeightPx = 200f,
            edgePx = 30f,
        )

        assertEquals(25f, drag.textAt(Offset(10f, 70f)).x)
        assertEquals(0f, drag.textAt(Offset(0f, 70f)).x)
    }

    @Test
    fun theToolbarGoesAboveThenBelowThenToTheCenter() {
        fun top(selectionTop: Float, selectionBottom: Float) = terminalSelectionToolbarTop(
            selectionTopPx = selectionTop,
            selectionBottomPx = selectionBottom,
            toolbarHeightPx = 40f,
            canvasHeightPx = 200f,
            marginPx = 10f,
        )

        assertEquals(50f, top(selectionTop = 100f, selectionBottom = 120f))
        assertEquals(50f, top(selectionTop = 20f, selectionBottom = 40f))
        assertEquals(80f, top(selectionTop = 0f, selectionBottom = 200f))
    }
}
