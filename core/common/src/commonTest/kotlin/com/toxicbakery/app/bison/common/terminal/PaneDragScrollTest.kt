package com.toxicbakery.app.bison.common.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaneDragScrollTest {
    @Test
    fun aFastDragMovesOneLineForEachCellHeight() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        var totalLines = 0
        repeat(5) {
            val step = dragScroll.onPan(panX = 0f, panY = 25f, cellHeightPx = 20f, touchSlopPx = 8f)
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
        dragScroll.start()
        var totalLines = 0
        repeat(4) {
            val step = dragScroll.onPan(panX = 0f, panY = -30f, cellHeightPx = 20f, touchSlopPx = 8f)
            totalLines += step.lineDelta
        }
        assertEquals(-6, totalLines)
    }

    @Test
    fun anEventWithMoreSidewaysMovementGivesNoLine() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        val step = dragScroll.onPan(panX = 10f, panY = 9f, cellHeightPx = 20f, touchSlopPx = 8f)
        assertEquals(PaneDragScrollStep(lineDelta = 0, consume = false), step)
    }

    @Test
    fun aSmallCellHeightUsesTheMinimumHeight() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        var totalLines = 0
        repeat(3) {
            val step = dragScroll.onPan(panX = 0f, panY = 4f, cellHeightPx = 2f, touchSlopPx = 8f)
            totalLines += step.lineDelta
        }
        assertEquals(1, totalLines)
    }

    @Test
    fun aSlowDragScrollsEachLineOfItsMovement() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        var totalLines = 0
        repeat(60) {
            val step = dragScroll.onPan(panX = 0f, panY = 2f, cellHeightPx = 20f, touchSlopPx = 8f)
            totalLines += step.lineDelta
        }
        assertEquals(6, totalLines)
    }

    @Test
    fun aSlowDragUpScrollsEachLineOfItsMovement() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        var totalLines = 0
        repeat(60) {
            val step = dragScroll.onPan(panX = 0f, panY = -2f, cellHeightPx = 20f, touchSlopPx = 8f)
            totalLines += step.lineDelta
        }
        assertEquals(-6, totalLines)
    }

    @Test
    fun aDragWithSidewaysJitterScrollsItsVerticalMovement() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        var totalLines = 0
        repeat(20) { index ->
            val step = if (index % 2 == 0) {
                dragScroll.onPan(panX = 3f, panY = 2f, cellHeightPx = 20f, touchSlopPx = 8f)
            } else {
                dragScroll.onPan(panX = -3f, panY = 4f, cellHeightPx = 20f, touchSlopPx = 8f)
            }
            totalLines += step.lineDelta
        }
        assertEquals(3, totalLines)
    }

    @Test
    fun eachDragStartsWithNoRemainder() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        var firstLines = 0
        repeat(3) {
            firstLines += dragScroll.onPan(panX = 0f, panY = 13f, cellHeightPx = 20f, touchSlopPx = 8f).lineDelta
        }
        assertEquals(1, firstLines)

        dragScroll.start()
        var secondLines = 0
        repeat(2) {
            secondLines += dragScroll.onPan(panX = 0f, panY = -10f, cellHeightPx = 20f, touchSlopPx = 8f).lineDelta
        }
        assertEquals(-1, secondLines)
    }

    @Test
    fun aScrollingDragConsumesEachEvent() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        dragScroll.onPan(panX = 0f, panY = 10f, cellHeightPx = 20f, touchSlopPx = 8f)
        val secondStep = dragScroll.onPan(panX = 0f, panY = 1f, cellHeightPx = 20f, touchSlopPx = 8f)
        assertEquals(PaneDragScrollStep(lineDelta = 0, consume = true), secondStep)
    }

    @Test
    fun aMovementInTheSlopIsNoScroll() {
        val dragScroll = PaneDragScroll()
        dragScroll.start()
        repeat(3) {
            val step = dragScroll.onPan(panX = 0f, panY = 2f, cellHeightPx = 20f, touchSlopPx = 8f)
            assertEquals(PaneDragScrollStep(lineDelta = 0, consume = false), step)
        }
    }
}
