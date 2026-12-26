package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TerminalSelectionFrameTest {

    private val selection = TerminalSelectionRange("p1", startCol = 0, startRow = 0, endCol = 2, endRow = 0)
    private val first = selectionFrame("one", "two")
    private val second = selectionFrame("two", "six")

    private fun assertShown(expected: PaneSurfaceFrame, shown: TerminalSelectionFrame.Shown) {
        assertSame(expected, shown.frame)
        assertFalse(shown.selectionLost)
    }

    @Test
    fun withNoSelectionTheTerminalShowsEachNewFrame() {
        val frames = TerminalSelectionFrame()

        assertShown(first, frames.next(first, null))
        assertShown(second, frames.next(second, null))
    }

    @Test
    fun duringASelectionTheTextDoesNotMove() {
        val frames = TerminalSelectionFrame()
        frames.next(first, null)

        assertShown(first, frames.next(first, selection))
        val shown = frames.next(second, selection)

        assertShown(first, shown)
        assertEquals("one", shown.frame?.selectedText(selection))
        assertShown(second, frames.next(second, null))
    }

    @Test
    fun aChangeOfTheLayoutShowsTheNewFrameAndEndsTheSelection() {
        val otherPane = selectionFrame("one", "two", panes = listOf(selectionPane("p2", 0, 0, 3, 2, focused = true)))
        val otherSize = selectionFrame("one ", "two ")
        val split = selectionFrame(
            "one",
            "two",
            panes = listOf(selectionPane("p1", 0, 0, 3, 1, focused = true), selectionPane("p2", 0, 1, 3, 1)),
        )

        for (changed in listOf(otherPane, otherSize, split)) {
            val frames = TerminalSelectionFrame()
            frames.next(first, null)
            val shown = frames.next(changed, selection)

            assertSame(changed, shown.frame)
            assertTrue(shown.selectionLost)
        }
    }

    @Test
    fun aChangeOfTheFocusKeepsTheSelection() {
        val noFocus = selectionFrame("one", "two", panes = listOf(selectionPane("p1", 0, 0, 3, 2)))
        val frames = TerminalSelectionFrame()
        frames.next(first, null)

        assertShown(first, frames.next(noFocus, selection))
    }
}
