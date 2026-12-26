package com.toxicbakery.app.bison.common.terminal

import kotlin.test.Test
import kotlin.test.assertEquals

class TerminalMouseScrollTest {

    @Test
    fun oneWheelStepMovesThreeLines() {
        val scroll = TerminalMouseScroll()

        assertEquals(3, scroll.onWheel(deltaY = -1f))
        assertEquals(-3, scroll.onWheel(deltaY = 1f))
    }

    @Test
    fun smallStepsOfAWheelWithAHighResolutionAddUp() {
        val scroll = TerminalMouseScroll()

        assertEquals(listOf(0, 1, 1, 1), List(4) { scroll.onWheel(deltaY = -0.25f) })
    }

    @Test
    fun aSwipeMovesThePaneInTheDirectionOfAWheelWithTheSameSign() {
        val scroll = TerminalMouseScroll()

        assertEquals(0, scroll.onPan(panOffsetY = -12f, cellHeightPx = 20f))
        assertEquals(1, scroll.onPan(panOffsetY = -12f, cellHeightPx = 20f))
        // The direction changed, so the remainder of 4 px does not count.
        assertEquals(-1, scroll.onPan(panOffsetY = 20f, cellHeightPx = 20f))
        assertEquals(0, scroll.onPan(panOffsetY = -100f, cellHeightPx = 0f))
    }

    @Test
    fun aNewSwipeStartsWithNoRemainder() {
        val scroll = TerminalMouseScroll()
        scroll.onPan(panOffsetY = -19f, cellHeightPx = 20f)

        scroll.start()

        assertEquals(0, scroll.onPan(panOffsetY = -19f, cellHeightPx = 20f))
    }
}
