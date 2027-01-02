package com.toxicbakery.app.bison.mosh.surface

import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MoshTerminal
import com.toxicbakery.app.bison.mosh.term.MouseEncoding
import com.toxicbakery.app.bison.mosh.term.MouseTracking
import com.toxicbakery.app.bison.mosh.wire.HostEvent
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.CursorShape
import com.toxicbakery.app.bison.protocol.PaneLayoutPane
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneLayoutSplit
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection
import com.toxicbakery.app.bison.protocol.SurfaceRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MoshSurfaceComposerTest {

    private fun screenOf(columns: Int, rows: Int, ansi: String): MoshScreen {
        val terminal = MoshTerminal()
        return terminal.apply(
            MoshScreen.INITIAL,
            listOf(HostEvent.Resize(columns, rows), HostEvent.HostBytes(ansi.encodeToByteArray())),
        )
    }

    @Test
    fun scalesLayoutToViewportPlacesScreensAndDerivesSplits() {
        val snapshot = ClientShellSnapshot(
            bootId = "boot-42",
            focusedPaneId = "w1:p2",
            panes = listOf(
                ClientShellPane(paneId = "w1:p1", workspaceId = "w1", tabId = "w1:t1", label = "shell"),
                ClientShellPane(paneId = "w1:p2", workspaceId = "w1", tabId = "w1:t1", label = "agent"),
            ),
            agents = listOf(
                ClientShellAgent(paneId = "w1:p2", displayAgent = "Claude", agentStatus = AgentStatus.Working),
            ),
        )
        val layout = PaneLayoutSnapshot(
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 60u, 40u), focused = false),
                PaneLayoutPane("w1:p2", SurfaceRect(60u, 0u, 60u, 40u), focused = true),
            ),
            splits = listOf(
                PaneLayoutSplit(
                    id = "s0:root",
                    direction = PaneSurfaceSplitDirection.Vertical,
                    ratio = 0.5f,
                    rect = SurfaceRect(0u, 0u, 120u, 40u),
                ),
            ),
        )

        val leftScreen = screenOf(40, 20, "\u001b]2;left-title\u0007LEFT")
        val rightScreen = screenOf(40, 20, "\u001b[2;3HRIGHT")

        val composed = MoshSurfaceComposer.compose(
            snapshot = snapshot,
            layout = layout,
            revision = 9uL,
            moshScreens = mapOf("w1:p1" to leftScreen, "w1:p2" to rightScreen),
            viewportCols = 80,
            viewportRows = 20,
        )

        val frame = composed.frame
        assertEquals("boot-42", frame.bootId)
        assertEquals(9uL, frame.revision)
        assertEquals(80u.toUShort(), frame.cols)
        assertEquals(20u.toUShort(), frame.rows)
        assertEquals(2, frame.panes.size)
        assertEquals(SurfaceRect(0u, 0u, 40u, 20u), frame.panes[0].rect)
        assertEquals(SurfaceRect(40u, 0u, 40u, 20u), frame.panes[1].rect)
        assertEquals("left-title", frame.panes[0].title)
        assertEquals("Claude", frame.panes[1].title)
        assertEquals(AgentStatus.Working, frame.panes[1].agentStatus)
        assertFalse(frame.panes[0].focused)
        assertTrue(frame.panes[1].focused)

        assertEquals("L", frame.frame.cellAt(0, 0)?.symbol)
        assertEquals("T", frame.frame.cellAt(3, 0)?.symbol)
        assertEquals("R", frame.frame.cellAt(42, 1)?.symbol)
        assertEquals("T", frame.frame.cellAt(46, 1)?.symbol)

        // Focused cursor is offset by right pane's x=40, y=0.
        val cursor = assertNotNull(frame.frame.cursor)
        assertEquals(47u.toUShort(), cursor.x)
        assertEquals(1u.toUShort(), cursor.y)
        assertEquals(CursorShape.Block, cursor.shape)
        assertTrue(cursor.visible)

        // Split divider matches scaled 80x20 bounds.
        val split = frame.splits.single()
        assertEquals(SurfaceRect(40u, 0u, 1u, 20u), split.hitRect)
        assertEquals(emptyList(), split.path)

        // Both Mosh panes receive the Mosh mark by default.
        assertEquals(MoshPaneMark.Mosh, composed.paneMarks["w1:p1"]?.mark)
        assertEquals(MoshPaneMark.Mosh, composed.paneMarks["w1:p2"]?.mark)
    }

    @Test
    fun mapsColorsAttributesWideCharactersAndReverseVideo() {
        val snapshot = ClientShellSnapshot(focusedPaneId = "w1:p1")
        val layout = PaneLayoutSnapshot(
            panes = listOf(PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 20u, 8u), focused = true)),
        )
        // Set DECSET 5 (reverse video), hidden cursor (?25l), mouse 1002 + SGR 1006, styled text, wide char, and invisible char.
        val stream = buildString {
            append("\u001b[?5h\u001b[?25l\u001b[?1002h\u001b[?1006h")
            append("\u001b[1;2;3;4;9;38;5;196;48;2;10;20;30mA")
            append("\u001b[0;7mB")
            append("\u001b[0;8mC")
            append("\u001b[0m中")
        }
        val screen = screenOf(20, 8, stream)
        val composed = MoshSurfaceComposer.compose(
            snapshot = snapshot,
            layout = layout,
            revision = 1uL,
            moshScreens = mapOf("w1:p1" to screen),
        )

        val frameData = composed.frame.frame
        val cellA = assertNotNull(frameData.cellAt(0, 0))
        assertEquals("A", cellA.symbol)
        assertEquals(CellData.indexedColor(196), cellA.fg)
        assertEquals(CellData.rgbColor(10, 20, 30), cellA.bg)
        assertTrue(cellA.isBold)
        assertTrue(cellA.isDim)
        assertTrue(cellA.isItalic)
        assertTrue(cellA.isUnderline)
        assertTrue(cellA.isStrikethrough)
        // DECSET 5 flips non-inverse cells to reverse video.
        assertTrue(cellA.isReverse)

        // SGR 7 combined with DECSET 5 cancels reverse video (xor).
        val cellB = assertNotNull(frameData.cellAt(1, 0))
        assertEquals("B", cellB.symbol)
        assertFalse(cellB.isReverse)

        // SGR 8 conceals the symbol while keeping reverse video from DECSET 5.
        val cellC = assertNotNull(frameData.cellAt(2, 0))
        assertEquals(" ", cellC.symbol)
        assertTrue(cellC.isReverse)

        // Wide character occupies col 3 and marks col 4 as skip.
        val wideHead = assertNotNull(frameData.cellAt(3, 0))
        val wideTail = assertNotNull(frameData.cellAt(4, 0))
        assertEquals("中", wideHead.symbol)
        assertFalse(wideHead.skip)
        assertTrue(wideTail.skip)

        // Blank cell still carries reverse video under DECSET 5.
        val blank = assertNotNull(frameData.cellAt(10, 5))
        assertTrue(blank.isReverse)

        // Cursor visibility and mouse mode propagate to frame and pane metadata.
        val cursor = assertNotNull(frameData.cursor)
        assertFalse(cursor.visible)
        assertTrue(composed.frame.panes.single().mouseReporting)
        assertEquals(MouseTracking.ButtonMotion, composed.paneModes["w1:p1"]?.mouseTracking)
        assertEquals(MouseEncoding.Sgr, composed.paneModes["w1:p1"]?.mouseEncoding)
    }

    @Test
    fun mixesMoshPaneAndFallbackAnsiPaneWithMarksAndWrappedRows() {
        val snapshot = ClientShellSnapshot(focusedPaneId = "w1:p2")
        val layout = PaneLayoutSnapshot(
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 10u, 8u), focused = false),
                PaneLayoutPane("w1:p2", SurfaceRect(10u, 0u, 10u, 8u), focused = true),
            ),
        )
        // 12 characters wrap across row 0 into row 1 on a 10-column Mosh screen.
        val moshScreen = screenOf(10, 8, "0123456789AB")
        val marks = mapOf(
            "w1:p1" to MoshPaneMarkInfo(MoshPaneMark.Mosh),
            "w1:p2" to MoshPaneMarkInfo(
                mark = MoshPaneMark.UdpBlocked,
                unconfirmedCount = 3,
                reason = "No UDP reply after the network change",
            ),
        )

        val composed = MoshSurfaceComposer.compose(
            snapshot = snapshot,
            layout = layout,
            revision = 3uL,
            moshScreens = mapOf("w1:p1" to moshScreen),
            fallbackAnsiByPane = mapOf("w1:p2" to "\u001b[32mFALLBACK\u001b[0m"),
            paneMarks = marks,
        )

        assertEquals(mapOf(0 to 10), composed.frame.panes[0].continuedRows)
        assertEquals("A", composed.frame.frame.cellAt(0, 1)?.symbol)
        assertEquals("F", composed.frame.frame.cellAt(10, 0)?.symbol)
        assertEquals(CellData.indexedColor(2), composed.frame.frame.cellAt(10, 0)?.fg)

        val p2Mark = assertNotNull(composed.paneMarks["w1:p2"])
        assertEquals(MoshPaneMark.UdpBlocked, p2Mark.mark)
        assertEquals(3, p2Mark.unconfirmedCount)
        assertTrue(p2Mark.hasUnconfirmedKeys)
        assertEquals(setOf(MoshPaneMark.UdpBlocked, MoshPaneMark.NotConfirmed), p2Mark.activeMarks)
    }
}
