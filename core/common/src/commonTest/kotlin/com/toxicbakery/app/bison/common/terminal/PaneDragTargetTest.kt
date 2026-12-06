package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.app.bison.protocol.SurfaceRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaneDragTargetTest {
    private fun sideBySidePanes(
        p1Offset: UInt = 0u,
        p1Max: UInt = 100u,
        p2Offset: UInt = 0u,
        p2Max: UInt = 100u,
    ): List<PaneSurfacePane> = listOf(
        PaneSurfacePane(
            paneId = "p1",
            rect = SurfaceRect(x = 0u, y = 0u, width = 40u, height = 20u),
            scroll = PaneSurfaceScroll(offsetFromBottom = p1Offset, maxScrollback = p1Max),
            focused = true,
        ),
        PaneSurfacePane(
            paneId = "p2",
            rect = SurfaceRect(x = 40u, y = 0u, width = 40u, height = 20u),
            scroll = PaneSurfaceScroll(offsetFromBottom = p2Offset, maxScrollback = p2Max),
            focused = false,
        ),
    )

    @Test
    fun theFirstStepTargetsThePaneUnderTheFinger() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p2Offset = 5u, p2Max = 100u)
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p2", offsetFromBottom = 6),
            target.step(lineDelta = 1, panes = panes, col = 50, row = 3),
        )
    }

    @Test
    fun aDragOutsideEachPaneTargetsTheFocusedPane() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 0u, p1Max = 100u)
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 2),
            target.step(lineDelta = 2, panes = panes, col = 500, row = 3),
        )
    }

    @Test
    fun aDragStaysOnItsPane() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 0u, p1Max = 100u, p2Offset = 0u, p2Max = 100u)
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 1),
            target.step(lineDelta = 1, panes = panes, col = 5, row = 3),
        )
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 2),
            target.step(lineDelta = 1, panes = panes, col = 50, row = 3),
        )
    }

    @Test
    fun stepsAddUpFromTheOffsetAtTheStart() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 12u, p1Max = 263u)
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 13),
            target.step(lineDelta = 1, panes = panes, col = 5, row = 3),
        )
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 14),
            target.step(lineDelta = 1, panes = panes, col = 5, row = 3),
        )
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 11),
            target.step(lineDelta = -3, panes = panes, col = 5, row = 3),
        )
    }

    @Test
    fun aDragAtTheTopOfTheHistoryGivesNoRequest() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 263u, p1Max = 263u)
        target.start()
        assertNull(target.step(lineDelta = 1, panes = panes, col = 5, row = 3))
    }

    @Test
    fun aDragAtTheBottomGivesNoRequest() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 0u, p1Max = 263u)
        target.start()
        assertNull(target.step(lineDelta = -1, panes = panes, col = 5, row = 3))
    }

    @Test
    fun aDragWithNoPaneGivesNoRequest() {
        val target = PaneDragTarget()
        target.start()
        assertNull(target.step(lineDelta = 1, panes = emptyList(), col = 5, row = 3))
    }

    @Test
    fun startClearsTheTargetPane() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 0u, p1Max = 100u, p2Offset = 5u, p2Max = 100u)
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 1),
            target.step(lineDelta = 1, panes = panes, col = 5, row = 3),
        )
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p2", offsetFromBottom = 6),
            target.step(lineDelta = 1, panes = panes, col = 50, row = 3),
        )
    }

    @Test
    fun aPaneWithNoKnownHistoryHasNoTopLimit() {
        val target = PaneDragTarget()
        val panes = sideBySidePanes(p1Offset = 30u, p1Max = 0u)
        target.start()
        assertEquals(
            PaneDragScrollRequest(paneId = "p1", offsetFromBottom = 40),
            target.step(lineDelta = 10, panes = panes, col = 5, row = 3),
        )
    }
}
