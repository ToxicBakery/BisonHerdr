package com.toxicbakery.app.bison.common.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaneDragScrollTest {
    @Test
    fun aFastDragMovesOneLineForEachCellHeight() {
        val dragScroll = PaneDragScroll()
        var totalLines = 0
        repeat(5) {
            val step = dragScroll.onPan(panX = 0f, panY = 25f, cellHeightPx = 20f)
            totalLines += step.lineDelta
            if (step.lineDelta != 0) {
                assertTrue(step.consume)
            }
        }
        assertEquals(6, totalLines)
    }

    @Test
    fun aDragUpGivesNegativeLines() {
        val dragScroll = PaneDragScroll()
        var totalLines = 0
        repeat(4) {
            val step = dragScroll.onPan(panX = 0f, panY = -30f, cellHeightPx = 20f)
            totalLines += step.lineDelta
        }
        assertEquals(-6, totalLines)
    }

    @Test
    fun anEventWithMoreSidewaysMovementGivesNoLine() {
        val dragScroll = PaneDragScroll()
        val step = dragScroll.onPan(panX = 10f, panY = 9f, cellHeightPx = 20f)
        assertEquals(PaneDragScrollStep(lineDelta = 0, consume = false), step)
    }

    @Test
    fun aSmallCellHeightUsesTheMinimumHeight() {
        val dragScroll = PaneDragScroll()
        var totalLines = 0
        repeat(2) {
            val step = dragScroll.onPan(panX = 0f, panY = 4f, cellHeightPx = 2f)
            totalLines += step.lineDelta
        }
        assertEquals(1, totalLines)
    }
}
